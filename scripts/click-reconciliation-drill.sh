# Sourced by redirect-baseline.sh with a fresh database and an isolated broker.
reconcile_fixture() {
  docker run --rm -i --network "$stack" --cpus 1 --memory 256m \
    -e LINKFORGE_BOOTSTRAP_PASSWORD="$password" "$node_image" node --input-type=module - "$@" \
    < scripts/reconcile-fixture.mjs
}

audit_clicks() {
  local output=$1 day=$2 tenant=$3 link=$4 manifest=$5
  local outbox_scope="JSON_EXTRACT(payload,'$.linkId')=$link AND JSON_EXTRACT(payload,'$.tenantId')=$tenant
    AND DATE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.clickedAt')))='$day'"
  local detail_scope="link_id=$link AND tenant_id=$tenant AND DATE(clicked_at)='$day'"
  local daily_scope="link_id=$link AND tenant_id=$tenant AND stat_date='$day'"
  mkdir -p "$output"
  sql "SELECT JSON_OBJECT('eventId',event_id,'version',CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.linkVersion')) AS UNSIGNED),
    'variant', JSON_UNQUOTE(JSON_EXTRACT(payload,'$.variant')), 'status',status)
    FROM lf_outbox WHERE $outbox_scope" > "$output/outbox.jsonl"
  sql "SELECT JSON_OBJECT('eventId',COALESCE(event_id,CONCAT('log-',id)),'version',link_version,'variant',variant)
    FROM lf_click_log WHERE $detail_scope" > "$output/detail.jsonl"
  sql "SELECT JSON_OBJECT('eventId',event_id) FROM lf_consumed_event WHERE event_id IN (
    SELECT event_id FROM lf_outbox WHERE $outbox_scope
    UNION SELECT COALESCE(event_id,CONCAT('log-',id)) FROM lf_click_log WHERE $detail_scope
  )" > "$output/consumed.jsonl"
  sql "SELECT JSON_OBJECT('day',DATE_FORMAT(stat_date,'%Y-%m-%d'),'clicks',clicks)
    FROM lf_click_daily WHERE $daily_scope" > "$output/daily.jsonl"
  sql "SELECT JSON_OBJECT('variant',dim_value,'clicks',clicks)
    FROM lf_click_dim_daily WHERE $daily_scope AND dim_type='variant'" > "$output/variant.jsonl"
  sql "SELECT JSON_OBJECT('eventId',event_id,'status',status)
    FROM lf_webhook_delivery WHERE tenant_id=$tenant" > "$output/webhook.jsonl"
  node scripts/reconcile-clicks.mjs "$manifest" "$output" | tee "$output/differences.tsv"
}

run_click_reconciliation() {
  local output=target/reconcile day tenant link started recovery payload
  mkdir -p "$output"
  start_app true
  reconcile_fixture setup
  day=$(sql "SELECT DATE_FORMAT(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 8 HOUR),'%Y-%m-%d')")
  code=springaudit
  read -r tenant link < <(sql "SELECT tenant_id,id FROM lf_short_link WHERE code='$code'")
  [[ "$tenant" =~ ^[0-9]+$ && "$link" =~ ^[0-9]+$ ]]

  remove_click_binding
  reconcile_fixture click 1
  reconcile_fixture publish 2
  reconcile_fixture click 2
  reconcile_fixture publish 3
  reconcile_fixture click 3
  wait_for 60 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='PENDING' AND attempts>0" 3
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 0
  sql "SELECT JSON_OBJECT('eventId',event_id,'tenantId',$tenant,'linkId',$link,
    'day',DATE_FORMAT(DATE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.clickedAt'))),'%Y-%m-%d'),
    'marker',JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userAgent'))) FROM lf_outbox ORDER BY id" > "$output/captured.jsonl"
  node scripts/reconcile-fixture.mjs manifest "$output/captured.jsonl" "$day" > "$output/manifest.json"

  started=$SECONDS
  restore_click_binding
  wait_for 90 consumed 3
  wait_for 60 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='SENT'" 3
  recovery=$((SECONDS-started))
  audit_clicks "$output/first" "$day" "$tenant" "$link" "$output/manifest.json"

  while IFS= read -r payload; do publish "$payload"; done < <(sql "SELECT payload FROM lf_outbox ORDER BY id")
  # Single consumer. This DLQ marker is processed after the replayed messages.
  publish '{"eventId":"audit-replay-barrier","tenantId":1,"code":"barrier"}'
  wait_for 60 dlq_ready
  audit_clicks "$output/replayed" "$day" "$tenant" "$link" "$output/manifest.json"

  sql "UPDATE lf_click_dim_daily SET clicks=clicks+1 WHERE tenant_id=$tenant AND link_id=$link
    AND stat_date='$day' AND dim_type='variant' AND BINARY dim_value='A'"
  if audit_clicks "$output/corrupted" "$day" "$tenant" "$link" "$output/manifest.json"; then
    echo 'Reconciliation accepted an incorrect variant bucket' >&2
    return 1
  fi
  grep -Fx $'variant\t"A"\t2\t3\t1' "$output/corrupted/differences.tsv"
  sql "UPDATE lf_click_dim_daily SET clicks=clicks-1 WHERE tenant_id=$tenant AND link_id=$link
    AND stat_date='$day' AND dim_type='variant' AND BINARY dim_value='A'"

  docker exec -i -e MYSQL_PWD="$password" "$mysql" mysql -uroot linkforge <<'SQL'
DELIMITER //
CREATE TRIGGER fixture_reject_click BEFORE INSERT ON lf_click_log FOR EACH ROW
BEGIN
  IF NEW.user_agent = 'lf-audit-loss' THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'fixture click insert failed';
  END IF;
END//
SQL
  reconcile_fixture click loss
  assert_sql "SELECT COUNT(*) FROM lf_click_log WHERE user_agent='lf-audit-loss'" 0
  assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userAgent'))='lf-audit-loss'" 0
  driver scrape linkforge_click_record_failopen_total | tee "$output/failopen.txt" | grep -E ' +1\.0$'
  audit_clicks "$output/final" "$day" "$tenant" "$link" "$output/manifest.json"
  echo "RECONCILE OK recovery_seconds=$recovery persisted_redirects=3 unpersisted_302=1" | tee "$output/result.txt"
}
