#!/usr/bin/env bash
# Isolated Docker Linux topology, also runnable from Git Bash with Docker Desktop.
set -euo pipefail
export MSYS_NO_PATHCONV=1
cd "$(dirname "$0")/.."

jar=${1:?Usage: bash scripts/redirect-baseline.sh /absolute/path/to/linkforge.jar COMMIT [dev|prod|prod-smoke|console|reconcile|relay|slow|rabbit-migration]}
commit=${2:?Record the source commit}
profile=${3:-dev}
mode=benchmark
case "$profile" in
  prod-smoke) mode=smoke; profile=prod ;;
  console) mode=console; profile=dev ;;
  reconcile) mode=reconcile; profile=dev ;;
  relay) mode=relay; profile=dev ;;
  slow) mode=slow; profile=dev ;;
  rabbit-migration) mode=rabbit-migration; profile=dev ;;
esac
[[ -f "$jar" && "$profile" =~ ^(dev|prod)$ ]]
if command -v cygpath >/dev/null; then jar=$(cygpath -aw "$jar"); fi
stack="lf-redirect-$$"
mysql="$stack-mysql"
redis="$stack-redis"
broker="$stack-rabbit"
app="$stack-app"
app_b="$stack-app-b"
prometheus="$stack-prometheus"
java_image=${JAVA_IMAGE:-eclipse-temurin:17-jre}
node_image=${NODE_IMAGE:-node:22.23.5-bookworm-slim}
rabbit_old_image='rabbitmq:3.13.7-management-alpine@sha256:606d8c0d6b3c18d1da9afc53bc7cdb2a8d5486df91b5a9830e9e07626c9ae281'
rabbit_bridge_image='rabbitmq:4.2.9-management-alpine@sha256:f61cca7e9e3e75a42104d11115e09ad40caf8b938366206df32464d7c2bf2beb'
rabbit_release_image='rabbitmq:4.4.1-management-alpine@sha256:e5912b7339fb6562df504f7c3f82da41848890eb587f349980a3576a57c79f44'
rabbit_image=${RABBIT_IMAGE:-$rabbit_release_image}
rabbit_volume="$stack-rabbit-data"
rabbit_restored_volume="$stack-rabbit-restored"
password=local-isolated-fixture-only
fixture_db=linkforge
rabbit_backup_dir=
requests=${REQUESTS:-1500}
warmup=${WARMUP:-300}
concurrency=${CONCURRENCY:-10}

cleanup() {
  local code=$?
  docker unpause "$broker" >/dev/null 2>&1 || true
  if (( code != 0 )); then
    for container in "$app" "$app_b" "$prometheus" "$broker"; do
      if docker container inspect "$container" >/dev/null 2>&1; then
        docker logs --tail 40 "$container" 2>&1 || true
      fi
    done
  fi
  docker rm -f -v "$app" "$app_b" "$prometheus" "$broker" "$redis" "$mysql" >/dev/null 2>&1 || true
  docker volume rm "$rabbit_volume" "$rabbit_restored_volume" >/dev/null 2>&1 || true
  docker network rm "$stack" >/dev/null 2>&1 || true
  if [[ -n "$rabbit_backup_dir" ]]; then
    rm -f -- "$rabbit_backup_dir/broker.tar.gz" "$rabbit_backup_dir/mysql.sql"
    rmdir -- "$rabbit_backup_dir"
  fi
}
docker network create "$stack" >/dev/null
trap cleanup EXIT
docker run -d --name "$mysql" --network "$stack" --network-alias mysql --cpus 2 --memory 2g \
  --tmpfs /var/lib/mysql -e MYSQL_ROOT_PASSWORD="$password" -e MYSQL_DATABASE=linkforge \
  -e MYSQL_USER=linkforge -e MYSQL_PASSWORD="$password" mysql:8.0 \
  --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci --performance-schema=ON >/dev/null
docker run -d --name "$redis" --network "$stack" --network-alias redis --cpus 1 --memory 256m redis:7-alpine >/dev/null
start_broker() {
  local image=$1 mount=()
  if [[ -n "${2:-}" ]]; then mount=(-v "$2:/var/lib/rabbitmq"); fi
  docker run -d --name "$broker" --hostname rabbit --network "$stack" --network-alias rabbit \
    --cpus 1 --memory 768m "${mount[@]}" -e RABBITMQ_NODENAME=rabbit@rabbit \
    -e RABBITMQ_DEFAULT_USER=linkforge -e RABBITMQ_DEFAULT_PASS="$password" "$image" >/dev/null
}
if [[ "$mode" == rabbit-migration ]]; then
  rabbit_image=$rabbit_old_image
  docker volume create "$rabbit_volume" >/dev/null
  start_broker "$rabbit_image" "$rabbit_volume"
else
  start_broker "$rabbit_image"
fi

sql() { docker exec -e MYSQL_PWD="$password" "$mysql" mysql -NBr -uroot "$fixture_db" -e "$1"; }
driver() {
  docker run --rm -i --network "$stack" --cpus 1 --memory 256m \
    -e LINKFORGE_BOOTSTRAP_PASSWORD="$password" -e BASE_URL="${DRIVER_BASE_URL:-http://app:8080}" \
    -e BASE_URL_B="${DRIVER_BASE_URL_B:-}" -e MEASURE_POOL="${MEASURE_POOL:-0}" \
    -e LINKFORGE_FIXTURE_TOKEN \
    "$node_image" node --input-type=module - "$@" < scripts/redirect-baseline.mjs
}
wait_for() {
  local timeout=$1
  shift
  local deadline=$((SECONDS + timeout))
  until "$@"; do
    if (( SECONDS >= deadline )); then
      echo "Timed out after ${timeout}s waiting for $1" >&2
      return 1
    fi
    sleep 1
  done
}
db_ready() { docker exec "$mysql" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -h 127.0.0.1 -ulinkforge linkforge -e "SELECT 1"' >/dev/null 2>&1; }
wait_for 120 db_ready
broker_ready() { docker exec -u rabbitmq "$broker" rabbitmq-diagnostics -q check_running >/dev/null 2>&1; }
wait_for 120 broker_ready
for image in "$java_image" "$node_image"; do
  docker image inspect "$image" >/dev/null 2>&1 || docker pull "$image"
done
echo "source=$commit profile=$profile requests=$requests warmup=$warmup concurrency=$concurrency"
docker info --format 'kernel={{.KernelVersion}} arch={{.Architecture}} cpu={{.NCPU}} memoryBytes={{.MemTotal}}'
docker image inspect --format '{{.RepoTags}} {{.Id}}' "$java_image" "$node_image" mysql:8.0 redis:7-alpine "$rabbit_image"
docker run --rm "$java_image" java -version

start_app() {
  local instance=${3:-$app} alias=${4:-app} db_user=${5:-linkforge}
  local jwt=() ports=() fixture=()
  if [[ "$mode" == reconcile || "$mode" == relay || "$mode" == rabbit-migration ]]; then
    fixture=(-e LINKFORGE_WEBHOOK_SECRET_KEY=bGlua2ZvcmdlLWl0LXdlYmhvb2stbWFzdGVyLWtleSE=
      -e LINKFORGE_WEBHOOK_ALLOW_PRIVATE_TARGETS=true -e LINKFORGE_WEBHOOK_RELAY_ENABLED=false)
  fi
  if [[ "$mode" == relay ]]; then
    fixture+=(-e LINKFORGE_METRICS_BACKLOG_INTERVAL=1000
      -e "LINKFORGE_MQ_RELAY_LEASE_SECONDS=${LINKFORGE_MQ_RELAY_LEASE_SECONDS:-15}")
  fi
  if [[ "$mode" == console ]]; then ports=(-p 127.0.0.1::8080); fi
  if [[ "${2:-}" != missing-jwt ]]; then
    jwt=(-e JWT_SECRET=linkforge-isolated-benchmark-signing-key-only)
  fi
  docker create "${ports[@]}" "${fixture[@]}" --name "$instance" --network "$stack" --network-alias "$alias" --cpus 2 --memory 1g \
    -e SPRING_PROFILES_ACTIVE="$profile" -e TZ=Asia/Shanghai \
    -e "SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/$fixture_db?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=Asia/Shanghai" \
    -e SPRING_DATASOURCE_USERNAME="$db_user" -e SPRING_DATASOURCE_PASSWORD="$password" \
    -e SPRING_DATA_REDIS_HOST=redis -e SPRING_RABBITMQ_HOST=rabbit \
    -e SPRING_RABBITMQ_USERNAME=linkforge -e SPRING_RABBITMQ_PASSWORD="$password" \
    "${jwt[@]}" -e LINKFORGE_BOOTSTRAP_PASSWORD="$password" \
    -e LINKFORGE_LOGIN_RATE_MAX=100 -e LINKFORGE_LOGIN_ACCOUNT_RATE_MAX=100 \
    -e LINKFORGE_REDIRECT_RATE_MAX=1000000 -e LINKFORGE_MQ_RELAY_FIXED_DELAY_MS=500 \
    -e LINKFORGE_MQ_RECONCILE_INITIAL_DELAY_MS=3600000 -e LINKFORGE_MQ_RELAY_BATCH_SIZE=100 \
    -e LINKFORGE_SYNC_CLICK_ENABLED="$1" -e LINKFORGE_METRICS_SCRAPE_TOKEN="$password" \
    -e LINKFORGE_L1_ENABLED="${LINKFORGE_L1_ENABLED:-true}" \
    -e LINKFORGE_MQ_LISTENER_AUTO_STARTUP="${FIXTURE_CONSUMER_ENABLED:-true}" \
    "$java_image" java -Xms256m -Xmx512m -jar /linkforge.jar >/dev/null
  docker cp "$jar" "$instance:/linkforge.jar"
  docker start "$instance" >/dev/null
  if [[ "${2:-}" != missing-jwt ]]; then
    wait_for 120 app_ready "$instance"
    wait_for 120 bootstrap_ready
  fi
}
app_ready() { docker exec "${1:-$app}" bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080; printf "GET /api/health HTTP/1.0\r\n\r\n" >&3; read -r line <&3; [[ "$line" == *" 200 "* ]]' 2>/dev/null; }
bootstrap_ready() {
  [[ $(sql "SELECT COUNT(*) FROM lf_user u JOIN lf_tenant t ON t.id=u.tenant_id
           WHERE t.name='demo' AND u.username='admin'") == 1 ]]
}
consumed() { [[ $(sql "SELECT COALESCE(SUM(clicks),0) FROM lf_click_daily WHERE code='$code'") == "$1" ]]; }
read_digests() {
  sql "SELECT COUNT_STAR, DIGEST_TEXT FROM performance_schema.events_statements_summary_by_digest
       WHERE SCHEMA_NAME='linkforge' AND
       (DIGEST_TEXT LIKE 'SELECT%FROM \`lf_short_link\`%'
        OR DIGEST_TEXT LIKE 'SELECT%FROM \`lf_link_version\`%'
        OR DIGEST_TEXT LIKE 'SELECT%FROM \`lf_link_variant\`%'
        OR DIGEST_TEXT LIKE 'INSERT INTO \`lf_click%\`%'
        OR DIGEST_TEXT LIKE 'INSERT INTO \`lf_outbox\`%'
        OR DIGEST_TEXT LIKE 'INSERT INTO \`lf_consumed_event\`%') ORDER BY DIGEST_TEXT"
}

digest_deltas() {
  local after
  after=$(read_digests)
  awk -F '\t' '
    NR == FNR { before[$2] = $1; next }
    $1 > before[$2] { printf "%d\t%s\n", $1 - before[$2], $2 }
  ' <(printf '%s\n' "$before") - <<< "$after"
}

broker_management() {
  docker run --rm -i --network "$stack" --cpus 1 --memory 256m \
    -e LINKFORGE_BOOTSTRAP_PASSWORD="$password" "$node_image" node --input-type=module - "$@" \
    < scripts/rabbit-management-fixture.mjs
}
publish() { broker_management publish "$1"; }
queue_ready_count() {
  docker exec -u rabbitmq "$broker" rabbitmqctl -q list_queues name messages_ready | \
    tr -d '\r' | awk -v name="$1" '$1==name { print $2 }'
}
assert_sql() {
  local actual
  actual=$(sql "$1")
  if [[ "$actual" != "$2" ]]; then
    printf 'SQL assertion failed: expected [%s], got [%s]\n' "$2" "$actual" >&2
    return 1
  fi
}

remove_click_binding() { broker_management unbind; }
restore_click_binding() { broker_management bind; }
dlq_ready() { [[ $(queue_ready_count linkforge.click.dlq) == 1 ]]; }

prod_smoke() {
  start_app false missing-jwt
  [[ "$(docker wait "$app")" != 0 ]]
  docker logs "$app" 2>&1 | grep -F 'JWT_SECRET' | head -1
  docker rm -f -v "$app" >/dev/null
  start_app false
  docker logs "$app" 2>&1 | grep -F 'profile is active: "prod"'

  code=$(driver create)
  remove_click_binding
  driver load "$code" GET 1 1
  wait_for 60 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='PENDING' AND attempts>0 AND sent_at IS NULL" 1
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 0
  docker logs "$app" 2>&1 | grep -F '312 NO_ROUTE' | head -1
  sql "SELECT event_id,status,attempts,sent_at FROM lf_outbox"
  restore_click_binding
  wait_for 60 consumed 1
  wait_for 60 assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE status='SENT' AND sent_at IS NOT NULL" 1
  sql "SELECT event_id,status,attempts,sent_at FROM lf_outbox"
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event WHERE event_id=(SELECT event_id FROM lf_outbox)" 1
  driver report "$code" 1
  local scrape
  scrape=$(driver scrape)
  [[ "$scrape" =~ ^linkforge_outbox_sent_total.*' 1.0'$ ]]
  printf '%s\n' "$scrape"
  publish "$(sql "SELECT payload FROM lf_outbox")"

  code=$(driver create-variants)
  local link_id tenant_id time key payload i
  read -r link_id tenant_id < <(sql "SELECT id,tenant_id FROM lf_short_link WHERE code='$code'")
  time=$(sql "SELECT DATE_FORMAT(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 8 HOUR),'%Y-%m-%dT%H:%i:%s')")
  for i in {1..5}; do
    key=a; if (( i <= 2 )); then key=A; fi
    payload="{\"eventId\":\"prod-variant-$i\",\"tenantId\":$tenant_id,\"linkId\":$link_id,\"code\":\"$code\",\"clickedAt\":\"$time\",\"variant\":\"$key\"}"
    publish "$payload"
    publish "$payload"
  done
  # A valid JSON event with no linkId reaches the consumer transaction and
  # fails on the click-log NOT NULL constraint. This exercises the listener's
  # requeue policy rather than the converter's unconditional fatal rejection.
  publish "{\"eventId\":\"prod-missing-link-id\",\"tenantId\":$tenant_id,\"code\":\"$code\",\"clickedAt\":\"$time\"}"
  wait_for 60 dlq_ready
  echo "consumer rejection reached DLQ once"
  assert_sql "SELECT COUNT(*) FROM lf_consumed_event" 6
  assert_sql "SELECT SUM(clicks) FROM lf_click_daily" 6
  assert_sql "SELECT variant,COUNT(*) FROM lf_click_log WHERE link_id=$link_id GROUP BY variant,BINARY variant ORDER BY BINARY variant" $'A\t2\na\t3'
  assert_sql "SELECT dim_value,clicks FROM lf_click_dim_daily WHERE link_id=$link_id AND dim_type='variant' ORDER BY BINARY dim_value" $'A\t2\na\t3'
  driver variant-report "$code"

  local token original retry
  token=$(driver login)
  original=$(LINKFORGE_FIXTURE_TOKEN="$token" driver create-idempotent)
  docker stop "$redis" >/dev/null
  retry=$(LINKFORGE_FIXTURE_TOKEN="$token" driver create-idempotent)
  [[ "$original" == "$retry" ]] || { echo 'Lost the committed create result with Redis stopped' >&2; return 1; }
  assert_sql "SELECT COUNT(*) FROM lf_short_link WHERE original_url='https://example.com/prod-idempotency'" 1
  echo 'IDEMPOTENT CREATE OK redis=stopped rows=1'
  echo "PROD SMOKE OK"
}

if [[ "$mode" == smoke ]]; then prod_smoke; exit; fi
if [[ "$mode" == reconcile ]]; then
  source scripts/click-reconciliation-drill.sh
  run_click_reconciliation
  exit
fi
if [[ "$mode" == rabbit-migration ]]; then
  source scripts/click-reconciliation-drill.sh
  source scripts/rabbit-migration-drill.sh
  run_rabbit_migration
  exit
fi
if [[ "$mode" == relay ]]; then
  source scripts/click-reconciliation-drill.sh
  source scripts/dual-relay-drill.sh
  run_dual_relay
  exit
fi
if [[ "$mode" == console ]]; then
  start_app true
  BROWSER_BASE_URL="http://$(docker port "$app" 8080/tcp)" \
    LINKFORGE_BOOTSTRAP_PASSWORD="$password" node scripts/route-console-browser.mjs
  exit
fi

if [[ "$mode" == slow ]]; then
  source scripts/slow-redirect-drill.sh
  run_slow_redirect
  exit
fi

read -r -a scenarios <<< "${SCENARIOS:-head default-get outbox-get}"
for scenario in "${scenarios[@]}"; do
  method=GET; sync=true
  case "$scenario" in
    head) method=HEAD ;;
    default-get) ;;
    outbox-get) sync=false ;;
    *) echo "Unknown scenario $scenario" >&2; exit 1 ;;
  esac
  start_app "$sync"
  code=$(driver create)
  [[ "$code" =~ ^[A-Za-z0-9]+$ ]]
  echo "scenario=$scenario method=$method sync=$sync code=$code"
  driver load "$code" "$method" "$warmup" "$concurrency"
  if [[ "$method" == GET ]]; then wait_for 600 consumed "$warmup"; fi
  before=$(read_digests)
  driver load "$code" "$method" "$requests" "$concurrency"
  echo "SQL at client completion"; digest_deltas
  expected=0
  if [[ "$method" == GET ]]; then expected=$((warmup + requests)); fi
  wait_for 900 consumed "$expected"
  echo "SQL after consumer catch-up"; digest_deltas
  assert_sql "SELECT COUNT(*) FROM lf_click_log WHERE code='$code'" "$expected"
  assert_sql "SELECT COUNT(*) FROM lf_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.code'))='$code'" "$expected"
  driver report "$code" "$expected"
  docker rm -f -v "$app" >/dev/null
done
