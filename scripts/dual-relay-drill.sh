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

run_dual_relay() {
  local output=target/dual-relay code=springaudit locked_event lease_event lock_pid lock_session
  local started recovered lease_sample failed_sample
  mkdir -p "$output"
  start_app true
  sql "CREATE USER 'linkforge_b'@'%' IDENTIFIED BY '$password'; GRANT ALL ON linkforge.* TO 'linkforge_b'@'%'"
  start_app true "" "$app_b" app-b linkforge_b
  reconcile_fixture setup
  start_relay_prometheus "$output"
  wait_for 20 sample_after 0 "$output/empty.metrics"
  [[ $(metric_value linkforge_webhook_failed "$output/empty.metrics") == 0 ]]
  [[ $(metric_value linkforge_outbox_pending "$output/empty.metrics") == 0 ]]

  broker_management observation-queue linkforge.fixture.confirm
  broker_management bind linkforge.fixture.confirm

  # Phase 1: Outbox backlog age alert + FOR UPDATE SKIP LOCKED disjoint claiming.
  # Lock one aged PENDING row in a separate MySQL session and prove both active
  # relays skip it without blocking while draining 4 concurrent events exactly once
  # (zero N*x simultaneous duplicate publishes).
  sql "CREATE TRIGGER fixture_defer_outbox BEFORE INSERT ON lf_outbox FOR EACH ROW
    SET NEW.next_attempt_at=NOW() + INTERVAL 10 SECOND, NEW.created_at=NOW() - INTERVAL 125 SECOND"
  reconcile_fixture click 1
  sql "DROP TRIGGER fixture_defer_outbox"
  locked_event=$(sql "SELECT event_id FROM lf_outbox")
  [[ "$locked_event" =~ ^[A-Za-z0-9-]+$ ]]
  sql "START TRANSACTION; SELECT id FROM lf_outbox WHERE event_id='$locked_event' FOR UPDATE;
    SELECT GET_LOCK('fixture_skip_lock', 1); SELECT SLEEP(120)" > "$output/hold.txt" 2> "$output/hold-error.txt" &
  lock_pid=$!
  lock_ready() { [[ $(sql "SELECT IS_USED_LOCK('fixture_skip_lock')") =~ ^[0-9]+$ ]]; }
  wait_for 10 lock_ready
  lock_session=$(sql "SELECT IS_USED_LOCK('fixture_skip_lock')")

  wait_for 22 relay_alert LinkForgeOutboxPendingTooOld > "$output/outbox-age-alert.jsonl"
  sql "SELECT event_id,status,attempts,TIMESTAMPDIFF(SECOND,created_at,NOW()) AS age_seconds
       FROM lf_outbox WHERE status='PENDING' ORDER BY created_at" | tee "$output/event-from-alert.tsv"
  assert_sql "SELECT event_id FROM lf_outbox WHERE status='PENDING'" "$locked_event"

  locked_due() { [[ $(sql "SELECT COUNT(*) FROM lf_outbox WHERE event_id='$locked_event' AND next_attempt_at <= NOW()") == 1 ]]; }
  wait_for 15 locked_due
  for _ in 1 2 3 4; do
    reconcile_fixture click 1
  done
  wait_for 25 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE event_id<>'$locked_event' AND status='SENT'" 4
  assert_sql "SELECT status FROM lf_outbox WHERE event_id='$locked_event'" PENDING
  disjoint_confirmed() { [[ $(queue_ready_count linkforge.fixture.confirm) == 4 ]]; }
  wait_for 10 disjoint_confirmed
  wait_for 25 consumed 4
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 4
  echo "SKIP LOCKED OK: locked_event=$locked_event skipped; 4 events delivered once with dual active relays"

  # Release the row lock and confirm locked_event drains once as well.
  sql "KILL CONNECTION $lock_session"
  wait "$lock_pid" || true
  sql "UPDATE lf_outbox SET next_attempt_at=NOW() WHERE event_id='$locked_event' AND status='PENDING'"
  wait_for 25 assert_sql "SELECT status FROM lf_outbox WHERE event_id='$locked_event'" SENT
  unlocked_confirmed() { [[ $(queue_ready_count linkforge.fixture.confirm) == 5 ]]; }
  wait_for 10 unlocked_confirmed
  wait_for 25 consumed 5

  # Phase 2: Crashed-worker PROCESSING lease expiry failover + idempotent consumer.
  # Seed a fresh click directly in PROCESSING with a 12s lease, simulate app having
  # published it right before SIGKILL, verify BacklogGauges counts the leased row and
  # surviving app-b skips it while leased, then verify automatic reclaim after expiry
  # with zero double counting in lf_consumed_event / aggregates.
  relay_metrics > "$output/pre-lease.metrics"
  lease_sample=$(metric_value linkforge_backlog_sampled_timestamp_seconds "$output/pre-lease.metrics")
  sql "CREATE TRIGGER fixture_lease_crash BEFORE INSERT ON lf_outbox FOR EACH ROW
    SET NEW.status='PROCESSING', NEW.locked_until=DATE_ADD(NOW(), INTERVAL 12 SECOND)"
  reconcile_fixture click 1
  sql "DROP TRIGGER fixture_lease_crash"
  lease_event=$(sql "SELECT event_id FROM lf_outbox WHERE status='PROCESSING'")
  [[ "$lease_event" =~ ^[A-Za-z0-9-]+$ ]]
  publish "$(sql "SELECT payload FROM lf_outbox WHERE event_id='$lease_event'")"

  started=$SECONDS
  docker kill "$app" >/dev/null
  [[ $(docker wait "$app") == 137 ]]

  processing_visible() {
    sample_after "$lease_sample" "$output/processing-lease.metrics" || return 1
    [[ $(metric_value linkforge_outbox_pending "$output/processing-lease.metrics") -ge 1 ]]
  }
  wait_for 10 processing_visible
  assert_sql "SELECT status FROM lf_outbox WHERE event_id='$lease_event'" PROCESSING

  wait_for 30 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE event_id='$lease_event' AND status='SENT' AND locked_until IS NULL AND sent_at IS NOT NULL" 1
  recovered=$((SECONDS-started))
  reclaimed_confirmed() { [[ $(queue_ready_count linkforge.fixture.confirm) == 7 ]]; }
  wait_for 15 reclaimed_confirmed
  wait_for 25 consumed 6
  primary_drained() {
    local messages
    messages=$(docker exec -u rabbitmq "$broker" rabbitmqctl -q list_queues name messages |
      tr -d '\r' | awk '$1=="linkforge.click.queue" { print $2 }')
    [[ "$messages" == 0 ]]
  }
  wait_for 15 primary_drained
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 6
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event WHERE event_id='$lease_event'" 1
  assert_sql "SELECT COUNT(*) FROM lf_click_log WHERE link_id=(SELECT id FROM lf_short_link WHERE code='$code') AND link_version=1 AND BINARY variant='A'" 6
  assert_sql "SELECT clicks FROM lf_click_dim_daily WHERE link_id=(SELECT id FROM lf_short_link WHERE code='$code') AND dim_type='variant' AND BINARY dim_value='A'" 6
  assert_sql "SELECT COUNT(*) FROM lf_webhook_delivery WHERE status='PENDING'" 6
  DRIVER_BASE_URL=http://app-b:8080 driver scrape linkforge_outbox_sent_total > "$output/survivor-sent.metrics"
  cat "$output/survivor-sent.metrics"
  [[ $(metric_value linkforge_outbox_sent_total "$output/survivor-sent.metrics") -ge 1 ]]

  # Phase 3: Webhook backlog age, FAILED gauge, and stalled-sampler alert.
  sql "UPDATE lf_webhook_delivery SET created_at=NOW()-INTERVAL 30 SECOND WHERE event_id='evt_$lease_event'"
  webhook_age_visible() {
    relay_metrics > "$output/webhook-pending.metrics"
    [[ $(metric_value linkforge_outbox_pending "$output/webhook-pending.metrics") == 0 ]] &&
      [[ $(metric_value linkforge_webhook_pending "$output/webhook-pending.metrics") == 6 ]] &&
      [[ $(metric_value linkforge_webhook_failed "$output/webhook-pending.metrics") == 0 ]] &&
      [[ $(metric_value linkforge_webhook_oldest_pending_seconds "$output/webhook-pending.metrics") -ge 30 ]]
  }
  wait_for 18 webhook_age_visible

  sql "UPDATE lf_webhook_delivery SET status='FAILED'"
  failed_visible() {
    relay_metrics > "$output/webhook-failed.metrics"
    [[ $(metric_value linkforge_webhook_failed "$output/webhook-failed.metrics") == 6 ]] &&
      [[ $(metric_value linkforge_webhook_oldest_pending_seconds "$output/webhook-failed.metrics") == 0 ]]
  }
  wait_for 18 failed_visible

  sql "RENAME TABLE lf_webhook_delivery TO fixture_withheld_webhook_delivery"
  relay_metrics > "$output/stalled.metrics"
  failed_sample=$(metric_value linkforge_backlog_sampled_timestamp_seconds "$output/stalled.metrics")
  wait_for 115 relay_alert LinkForgeBacklogSampleStalled > "$output/sample-stalled-alert.jsonl"
  relay_metrics > "$output/still-stalled.metrics"
  [[ $(metric_value linkforge_backlog_sampled_timestamp_seconds "$output/still-stalled.metrics") == "$failed_sample" ]]
  [[ $(metric_value linkforge_webhook_failed "$output/still-stalled.metrics") == 6 ]]
  sql "RENAME TABLE fixture_withheld_webhook_delivery TO lf_webhook_delivery"
  wait_for 20 sample_after "$failed_sample" "$output/resumed.metrics"
  echo "DUAL RELAY OK locked_event=$locked_event lease_event=$lease_event recovery_seconds=$recovered broker_deliveries=7 aggregates=6" | tee "$output/result.txt"
}
