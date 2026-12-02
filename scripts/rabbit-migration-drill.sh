# Sourced by redirect-baseline.sh. Both broker volumes and both DB schemas are disposable.
rabbit_ctl() { docker exec -u rabbitmq "$broker" rabbitmqctl -q "$@"; }

stop_upgrade_broker() {
  docker stop --time 60 "$broker" >/dev/null
  docker rm "$broker" >/dev/null
}

check_upgrade_broker() {
  local label=$1 expected_version=$2 queue_report
  wait_for 120 broker_ready
  docker exec -u rabbitmq "$broker" rabbitmq-diagnostics -q server_version | tee "$migration_output/$label.version"
  grep -Fx "$expected_version" "$migration_output/$label.version"
  docker inspect -f '{{.Config.Image}} {{.Image}} {{.Config.Hostname}}' "$broker" | tee "$migration_output/$label.image"
  rabbit_ctl list_feature_flags name state > "$migration_output/$label.flags"
  queue_report=$(rabbit_ctl list_queues name type durable messages_ready)
  printf '%s\n' "$queue_report" | tee "$migration_output/$label.queues"
  grep -Fx $'linkforge.click.queue\tclassic\ttrue\t3' "$migration_output/$label.queues"
  grep -Fx $'linkforge.click.dlq\tclassic\ttrue\t0' "$migration_output/$label.queues"
}

rabbit_app_log() { docker logs "$app" 2>&1 | grep -F "$1"; }
last_click_event() { sql "SELECT event_id FROM lf_outbox ORDER BY id DESC LIMIT 1"; }
await_consumed_event() {
  local event=$1
  [[ "$event" =~ ^[A-Za-z0-9-]+$ ]]
  wait_for 45 assert_sql "SELECT status FROM lf_outbox WHERE event_id='$event'" SENT
  wait_for 45 assert_sql "SELECT COUNT(*) FROM lf_consumed_event WHERE event_id='$event'" 1
}

assert_migration_totals() {
  local expected=$1 expected_ids=$2
  assert_sql "SELECT GROUP_CONCAT(event_id ORDER BY event_id) FROM lf_consumed_event" "$expected_ids"
  assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='SENT'" "$expected"
  assert_sql "SELECT COUNT(*) FROM lf_click_log WHERE code='$code'" "$expected"
  assert_sql "SELECT clicks FROM lf_click_daily WHERE code='$code'" "$expected"
  assert_sql "SELECT SUM(clicks) FROM lf_click_dim_daily WHERE dim_type='variant'" "$expected"
  assert_sql "SELECT COUNT(*) FROM lf_webhook_delivery WHERE status='PENDING'" "$expected"
  driver report "$code" "$expected"
}

run_rabbit_migration() {
  local migration_output="$PWD/target/rabbit-migration" code=springaudit snapshot_ids current_ids payload
  local normal_event returned_event timeout_event recovery_start
  mkdir -p "$migration_output"
  rabbit_backup_dir=$(mktemp -d "$PWD/target/lf-rabbit-backup.XXXXXX")
  FIXTURE_CONSUMER_ENABLED=false start_app true
  reconcile_fixture setup
  reconcile_fixture click 1
  reconcile_fixture publish 2
  reconcile_fixture click 2
  reconcile_fixture publish 3
  reconcile_fixture click 3
  wait_for 30 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='SENT'" 3
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 0
  snapshot_ids=$(sql "SELECT GROUP_CONCAT(event_id ORDER BY event_id) FROM lf_outbox")
  printf '%s\n' "$snapshot_ids" > "$migration_output/snapshot-events.txt"
  docker stop --time 30 "$app" >/dev/null
  docker rm "$app" >/dev/null

  rabbit_ctl enable_feature_flag all
  check_upgrade_broker original 3.13.7
  grep -E '^khepri_db[[:space:]]+disabled$' "$migration_output/original.flags"
  stop_upgrade_broker

  docker run --rm -v "$rabbit_volume:/from:ro" --entrypoint tar "$java_image" -C /from -czf - . \
    > "$rabbit_backup_dir/broker.tar.gz"
  docker exec -e MYSQL_PWD="$password" "$mysql" mysqldump -uroot --single-transaction --no-tablespaces linkforge \
    > "$rabbit_backup_dir/mysql.sql"
  (cd "$rabbit_backup_dir" && sha256sum broker.tar.gz mysql.sql) | tee "$migration_output/snapshot.sha256"

  start_broker "$rabbit_bridge_image" "$rabbit_volume"
  check_upgrade_broker bridge 4.2.9
  rabbit_ctl enable_feature_flag all
  rabbit_ctl list_feature_flags name state | tee "$migration_output/bridge-after-flags.txt" |
    grep -E '^khepri_db[[:space:]]+enabled$'
  stop_upgrade_broker
  start_broker "$rabbit_release_image" "$rabbit_volume"
  check_upgrade_broker migrated 4.4.1
  start_app true
  wait_for 45 consumed 3
  assert_migration_totals 3 "$snapshot_ids"

  reconcile_fixture click 3
  normal_event=$(last_click_event)
  await_consumed_event "$normal_event"

  remove_click_binding
  reconcile_fixture click 3
  returned_event=$(last_click_event)
  [[ "$returned_event" =~ ^[A-Za-z0-9-]+$ && "$returned_event" != "$normal_event" ]]
  wait_for 25 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE event_id='$returned_event' AND status='PENDING' AND attempts>0" 1
  wait_for 5 rabbit_app_log "unroutable event $returned_event: 312 NO_ROUTE" | tee "$migration_output/mandatory-return.log"
  restore_click_binding
  await_consumed_event "$returned_event"

  docker pause "$broker" >/dev/null
  reconcile_fixture click 3
  timeout_event=$(last_click_event)
  [[ "$timeout_event" =~ ^[A-Za-z0-9-]+$ && "$timeout_event" != "$returned_event" ]]
  wait_for 25 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE event_id='$timeout_event' AND status='PENDING' AND attempts>0" 1
  wait_for 5 rabbit_app_log "publisher confirm timed out for event $timeout_event" | tee "$migration_output/confirm-timeout.log"
  docker unpause "$broker" >/dev/null
  await_consumed_event "$timeout_event"

  while IFS= read -r payload; do publish "$payload"; done < <(sql "SELECT payload FROM lf_outbox ORDER BY id")
  publish '{"eventId":"migration-replay-barrier","tenantId":1,"code":"barrier"}'
  wait_for 45 dlq_ready
  current_ids=$(sql "SELECT GROUP_CONCAT(event_id ORDER BY event_id) FROM lf_outbox")
  assert_migration_totals 6 "$current_ids"
  printf '%s\n' "$current_ids" > "$migration_output/current-events.txt"
  sql "SELECT event_id,status,attempts FROM lf_outbox ORDER BY id" | tee "$migration_output/current-result.tsv"

  docker stop --time 30 "$app" >/dev/null
  docker rm "$app" >/dev/null
  stop_upgrade_broker
  recovery_start=$SECONDS
  (cd "$rabbit_backup_dir" && sha256sum -c "$migration_output/snapshot.sha256")
  docker volume create "$rabbit_restored_volume" >/dev/null
  docker run --rm -i -v "$rabbit_restored_volume:/to" --entrypoint tar "$java_image" -C /to -xzpf - \
    < "$rabbit_backup_dir/broker.tar.gz"
  sql "CREATE DATABASE linkforge_recovered CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
       GRANT ALL ON linkforge_recovered.* TO 'linkforge'@'%'"
  fixture_db=linkforge_recovered
  docker exec -i -e MYSQL_PWD="$password" "$mysql" mysql -uroot "$fixture_db" < "$rabbit_backup_dir/mysql.sql"
  docker exec "$redis" redis-cli FLUSHDB >/dev/null
  start_broker "$rabbit_old_image" "$rabbit_restored_volume"
  check_upgrade_broker restored 3.13.7
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 0
  start_app true
  wait_for 45 consumed 3
  assert_migration_totals 3 "$snapshot_ids"
  sql "SELECT event_id,status,attempts FROM lf_outbox ORDER BY id" | tee "$migration_output/restored-result.tsv"
  echo "RABBIT MIGRATION OK upgraded=6 restored=3 restore_seconds=$((SECONDS-recovery_start))" | tee "$migration_output/result.txt"
}
