# Sourced by redirect-baseline.sh. Lock only the fixture's MySQL table.
slow_db_waiters() {
  sql "SELECT COUNT(DISTINCT CASE WHEN t.PROCESSLIST_USER='linkforge' THEN t.THREAD_ID END),
              COUNT(DISTINCT CASE WHEN t.PROCESSLIST_USER='linkforge_b' THEN t.THREAD_ID END)
       FROM performance_schema.metadata_locks l
       JOIN performance_schema.threads t ON t.THREAD_ID=l.OWNER_THREAD_ID
       WHERE l.OBJECT_SCHEMA='linkforge' AND l.OBJECT_NAME='$1' AND l.LOCK_STATUS='PENDING'"
}

run_slow_redirect() {
  local table=${SLOW_DB_TABLE:-lf_link_version} lock_pid lock_session load_pid before code i
  [[ "$table" == lf_short_link || "$table" == lf_link_version ]]
  if [[ "$table" == lf_link_version ]]; then
    # Cold-miss SingleFlight drill: warm RoutingSnapshotCache L1 serves lf_link_version
    # from memory with zero DB reads, so default L1 off to exercise SingleFlight
    # coalescing and timeout amplification against the locked table.
    LINKFORGE_L1_ENABLED=${LINKFORGE_L1_ENABLED:-false}
  fi
  start_app true
  sql "CREATE USER 'linkforge_b'@'%' IDENTIFIED BY '$password'; GRANT ALL ON linkforge.* TO 'linkforge_b'@'%'"
  start_app true "" "$app_b" app-b linkforge_b
  code=$(driver create)
  [[ "$code" =~ ^[A-Za-z0-9]+$ ]]
  driver load "$code" HEAD 8 4
  DRIVER_BASE_URL=http://app-b:8080 driver load "$code" HEAD 8 4
  before=$(read_digests)

  sql "LOCK TABLES $table WRITE; SELECT GET_LOCK('fixture_slow_redirect', 1); SELECT SLEEP(20)" >/dev/null &
  lock_pid=$!
  lock_ready() { [[ $(sql "SELECT IS_USED_LOCK('fixture_slow_redirect')") =~ ^[0-9]+$ ]]; }
  wait_for 5 lock_ready
  lock_session=$(sql "SELECT IS_USED_LOCK('fixture_slow_redirect')")
  echo "locked_table=$table l1_enabled=${LINKFORGE_L1_ENABLED:-true} applications=2 client_concurrency=32 HEAD_requests=32 singleflight_timeout_ms=500"
  DRIVER_BASE_URL_B=http://app-b:8080 MEASURE_POOL=1 driver load "$code" HEAD 32 32 &
  load_pid=$!

  local waiting_a waiting_b peak_a=0 peak_b=0
  echo $'unix_ms\tapp_a_sql_waiters\tapp_b_sql_waiters'
  for (( i=0; i<14; i++ )); do
    read -r waiting_a waiting_b < <(slow_db_waiters "$table")
    printf '%s\t%s\t%s\n' "$(date +%s%3N)" "$waiting_a" "$waiting_b"
    if (( waiting_a > peak_a )); then peak_a=$waiting_a; fi
    if (( waiting_b > peak_b )); then peak_b=$waiting_b; fi
    sleep 0.2
  done
  sql "KILL CONNECTION $lock_session"
  wait "$lock_pid" || true
  wait "$load_pid"
  echo "peak_blocked_sql_app_a=$peak_a peak_blocked_sql_app_b=$peak_b"
  (( peak_a >= 2 && peak_b >= 2 ))
  digest_deltas
  assert_sql "SELECT COUNT(*) FROM lf_click_log" 0
  assert_sql "SELECT COUNT(*) FROM lf_outbox" 0
}
