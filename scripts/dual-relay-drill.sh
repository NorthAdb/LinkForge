# Sourced by redirect-baseline.sh. All SQL controls use its ephemeral database.
start_relay_prometheus() {
  local output=$1
  cat > "$output/prometheus.yml" <<CONFIG
global:
  scrape_interval: 1s
  evaluation_interval: 1s
rule_files:
  - /etc/prometheus/backlog.rules.yml
scrape_configs:
  - job_name: linkforge
    metrics_path: /actuator/prometheus
    authorization:
      type: Bearer
      credentials: "$password"
    static_configs:
      - targets: ["app-b:8080"]
CONFIG
  docker create --name "$prometheus" --network "$stack" --network-alias prometheus \
    --cpus 1 --memory 384m prom/prometheus:v2.55.1 >/dev/null
  docker cp "$output/prometheus.yml" "$prometheus:/etc/prometheus/prometheus.yml"
  docker cp ops/observability/backlog.rules.yml "$prometheus:/etc/prometheus/backlog.rules.yml"
  docker start "$prometheus" >/dev/null
  docker exec "$prometheus" promtool check config /etc/prometheus/prometheus.yml
}

relay_metrics() { DRIVER_BASE_URL=http://app-b:8080 driver scrape linkforge_; }
relay_alert() { DRIVER_BASE_URL=http://prometheus:9090 driver alert "$1" 2>/dev/null; }
metric_value() {
  awk -v name="$1" '$1==name || index($1,name "{")==1 { printf "%.0f\n", $NF; seen=1 }
    END { if (!seen) exit 1 }' "${2:--}"
}

sample_after() {
  local previous=$1 output=$2 timestamp
  relay_metrics > "$output"
  timestamp=$(metric_value linkforge_backlog_sampled_timestamp_seconds "$output") || return 1
  (( timestamp > previous ))
}

relay_waiters() {
  sql "SELECT DISTINCT t.PROCESSLIST_USER, t.PROCESSLIST_ID
    FROM performance_schema.data_lock_waits w
    JOIN performance_schema.threads t ON t.THREAD_ID=w.REQUESTING_THREAD_ID
    WHERE t.PROCESSLIST_USER IN ('linkforge','linkforge_b')
      AND t.PROCESSLIST_INFO LIKE 'UPDATE lf_outbox%sent_at%'
    ORDER BY t.PROCESSLIST_USER"
}

both_relays_waiting() {
  local result
  result=$(relay_waiters)
  [[ "$result" == $'linkforge\t'* && "$result" == *$'\nlinkforge_b\t'* ]]
}

queue_ready_count() {
  docker exec -u rabbitmq "$broker" rabbitmqctl -q list_queues name messages_ready |
    tr -d '\r' | awk -v name="$1" '$1==name { print $2 }'
}

run_dual_relay() {
  local output=target/dual-relay code=springaudit event lock_pid lock_session relay_a_session started recovered failed_sample
  mkdir -p "$output"
  start_app true
  sql "CREATE USER 'linkforge_b'@'%' IDENTIFIED BY '$password'; GRANT ALL ON linkforge.* TO 'linkforge_b'@'%'"
  start_app true "" "$app_b" app-b linkforge_b
  reconcile_fixture setup
  start_relay_prometheus "$output"
  wait_for 20 sample_after 0 "$output/empty.metrics"
  [[ $(metric_value linkforge_webhook_failed "$output/empty.metrics") == 0 ]]
  [[ $(metric_value linkforge_outbox_pending "$output/empty.metrics") == 0 ]]

  mq declare queue name=linkforge.fixture.confirm durable=false
  mq declare binding source=linkforge.click.exchange destination_type=queue \
    destination=linkforge.fixture.confirm routing_key=click.recorded
  sql "CREATE TRIGGER fixture_defer_outbox BEFORE INSERT ON lf_outbox FOR EACH ROW
    SET NEW.next_attempt_at=NOW() + INTERVAL 25 SECOND, NEW.created_at=NOW() - INTERVAL 125 SECOND"
  reconcile_fixture click 1
  event=$(sql "SELECT event_id FROM lf_outbox")
  [[ "$event" =~ ^[A-Za-z0-9-]+$ ]]
  sql "START TRANSACTION; SELECT id FROM lf_outbox WHERE event_id='$event' FOR UPDATE;
    SELECT GET_LOCK('fixture_confirm_before_mark', 1); SELECT SLEEP(120)" > "$output/hold.txt" 2> "$output/hold-error.txt" &
  lock_pid=$!
  lock_ready() { [[ $(sql "SELECT IS_USED_LOCK('fixture_confirm_before_mark')") =~ ^[0-9]+$ ]]; }
  wait_for 10 lock_ready
  lock_session=$(sql "SELECT IS_USED_LOCK('fixture_confirm_before_mark')")

  wait_for 22 relay_alert LinkForgeOutboxPendingTooOld > "$output/outbox-age-alert.jsonl"
  sql "SELECT event_id,status,attempts,TIMESTAMPDIFF(SECOND,created_at,NOW()) AS age_seconds
       FROM lf_outbox WHERE status='PENDING' ORDER BY created_at" | tee "$output/event-from-alert.tsv"
  assert_sql "SELECT event_id FROM lf_outbox WHERE status='PENDING'" "$event"

  wait_for 45 both_relays_waiting
  relay_waiters | tee "$output/confirmed-waiters.tsv"
  relay_a_session=$(awk '$1=="linkforge" {print $2}' "$output/confirmed-waiters.tsv")
  [[ "$relay_a_session" =~ ^[0-9]+$ ]]
  confirmed_copies() { [[ $(queue_ready_count linkforge.fixture.confirm) == 2 ]]; }
  wait_for 12 confirmed_copies
  echo "both instances confirmed event=$event, two routed copies, status still PENDING"

  started=$SECONDS
  docker kill "$app" >/dev/null
  [[ $(docker inspect -f '{{.State.ExitCode}}' "$app") == 137 ]]
  if [[ $(sql "SELECT COUNT(*) FROM performance_schema.threads WHERE PROCESSLIST_ID=$relay_a_session") == 1 ]]; then
    sql "KILL CONNECTION $relay_a_session"
  fi
  sql "KILL CONNECTION $lock_session"
  wait "$lock_pid" || true
  wait_for 25 assert_sql "SELECT status FROM lf_outbox WHERE event_id='$event'" SENT
  recovered=$((SECONDS-started))
  wait_for 25 consumed 1
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event WHERE event_id='$event'" 1
  assert_sql "SELECT COUNT(*) FROM lf_click_log WHERE COALESCE(event_id,CONCAT('log-',id))='$event' AND link_version=1 AND BINARY variant='A'" 1
  assert_sql "SELECT clicks FROM lf_click_dim_daily WHERE link_id=(SELECT id FROM lf_short_link WHERE code='$code') AND dim_type='variant' AND BINARY dim_value='A'" 1
  assert_sql "SELECT COUNT(*) FROM lf_webhook_delivery WHERE event_id='evt_$event' AND status='PENDING'" 1
  DRIVER_BASE_URL=http://app-b:8080 driver scrape linkforge_outbox_sent_total | tee "$output/survivor-sent.metrics" | grep -E ' +1\.0$'

  sql "UPDATE lf_webhook_delivery SET created_at=NOW()-INTERVAL 30 SECOND WHERE event_id='evt_$event'"
  webhook_age_visible() {
    relay_metrics > "$output/webhook-pending.metrics"
    [[ $(metric_value linkforge_outbox_pending "$output/webhook-pending.metrics") == 0 ]] &&
      [[ $(metric_value linkforge_webhook_pending "$output/webhook-pending.metrics") == 1 ]] &&
      [[ $(metric_value linkforge_webhook_failed "$output/webhook-pending.metrics") == 0 ]] &&
      [[ $(metric_value linkforge_webhook_oldest_pending_seconds "$output/webhook-pending.metrics") -ge 30 ]]
  }
  wait_for 18 webhook_age_visible

  sql "UPDATE lf_webhook_delivery SET status='FAILED' WHERE event_id='evt_$event'"
  failed_visible() {
    relay_metrics > "$output/webhook-failed.metrics"
    [[ $(metric_value linkforge_webhook_failed "$output/webhook-failed.metrics") == 1 ]] &&
      [[ $(metric_value linkforge_webhook_oldest_pending_seconds "$output/webhook-failed.metrics") == 0 ]]
  }
  wait_for 18 failed_visible

  sql "RENAME TABLE lf_webhook_delivery TO fixture_withheld_webhook_delivery"
  relay_metrics > "$output/stalled.metrics"
  failed_sample=$(metric_value linkforge_backlog_sampled_timestamp_seconds "$output/stalled.metrics")
  wait_for 115 relay_alert LinkForgeBacklogSampleStalled > "$output/sample-stalled-alert.jsonl"
  relay_metrics > "$output/still-stalled.metrics"
  [[ $(metric_value linkforge_backlog_sampled_timestamp_seconds "$output/still-stalled.metrics") == "$failed_sample" ]]
  [[ $(metric_value linkforge_webhook_failed "$output/still-stalled.metrics") == 1 ]]
  sql "RENAME TABLE fixture_withheld_webhook_delivery TO lf_webhook_delivery"
  wait_for 20 sample_after "$failed_sample" "$output/resumed.metrics"
  echo "DUAL RELAY OK event=$event recovery_seconds=$recovered broker_deliveries=2 aggregates=1" | tee "$output/result.txt"
}
