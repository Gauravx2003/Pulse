#!/usr/bin/env bash
# One benchmark run of one configuration (see README.md).
#
# Usage: run.sh <A|B|C|D> <run number>      A=1, B=2, C=4, D=8 HTTP verticle instances (+1 scheduler)
#        run.sh build                        only build the instrumented jar
#        run.sh template                     only (re)create the template database
#
# Builds BENCH_COMMIT plus instrumentation.patch in a throw-away git worktree (.work/src), never the
# developer's checkout. Every run starts from a fresh copy of the template database pulse_bench_tpl
# (migrations + demo seed + closed periods frozen), so all runs see identical data.
#
# Env (defaults): DB_HOST [localhost] DB_PORT [5432] DB_USER [pulse] DB_PASSWORD [pulse_secret_dev]
#   BENCH_COMMIT [bac0cad] BENCH_PORT [8098] BENCH_HEAP [2g] BENCH_POOL [10] BENCH_TODAY [2026-09-28]
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(git -C "$here" rev-parse --show-toplevel)"
work="$here/.work"
src="$work/src"
jar="$work/pulse-backend-bench.jar"

export DB_HOST="${DB_HOST:-localhost}" DB_PORT="${DB_PORT:-5432}" DB_USER="${DB_USER:-pulse}"
export DB_PASSWORD="${DB_PASSWORD:-pulse_secret_dev}"
export PGHOST="$DB_HOST" PGPORT="$DB_PORT" PGUSER="$DB_USER" PGPASSWORD="$DB_PASSWORD"
BENCH_COMMIT="${BENCH_COMMIT:-bac0cad}"
PORT="${BENCH_PORT:-8098}"
HEAP="${BENCH_HEAP:-2g}"
POOL="${BENCH_POOL:-10}"
TODAY="${BENCH_TODAY:-2026-09-28}"
TPL=pulse_bench_tpl
RUNDB=pulse_bench_run

log() { echo "$(date +%T) $*"; }

build() {
  if [ ! -d "$src" ]; then
    git -C "$repo" worktree add --detach "$src" "$BENCH_COMMIT" >/dev/null
  fi
  if [ ! -f "$src/backend/calc/core/CalcBench.java" ]; then
    git -C "$src" checkout -q --detach "$BENCH_COMMIT"
    git -C "$src" apply "$here/instrumentation.patch"
  fi
  log "building instrumented jar ($(git -C "$src" rev-parse --short HEAD) + patch)"
  mvn -q -o -f "$src/backend/pom.xml" package -DskipTests > "$work/build.log" 2>&1 \
    || mvn -q -f "$src/backend/pom.xml" package -DskipTests > "$work/build.log" 2>&1
  cp "$src/backend/target/pulse-backend-1.0.0-SNAPSHOT-fat.jar" "$jar"
}

# Starts the bench JVM on database $1 with $2 HTTP instances; extra JVM flags follow. Sets $pid.
start_jvm() {
  local db="$1" n="$2" logfile="$3"; shift 3
  PORT="$PORT" DB_NAME="$db" PULSE_PROFILE=development PULSE_DEMO_SEED=true PULSE_TODAY="$TODAY" \
    PULSE_DB_POOL_SIZE="$POOL" PULSE_SECRET_KEY="$(head -c 32 /dev/urandom | base64)" \
    java -Xms"$HEAP" -Xmx"$HEAP" -XX:+UseG1GC -XX:+AlwaysPreTouch "$@" \
    -Dpulse.bench=true -Dbench.httpInstances="$n" -cp "$jar" com.pulse.BenchMain > "$logfile" 2>&1 &
  pid=$!
  for _ in $(seq 1 240); do
    grep -q "BENCH READY" "$logfile" && return 0
    kill -0 "$pid" 2>/dev/null || { echo "JVM exited during start; see $logfile" >&2; tail -20 "$logfile" >&2; exit 1; }
    sleep 0.5
  done
  echo "JVM did not get ready in 120 s; see $logfile" >&2; kill "$pid"; exit 1
}

stop_jvm() { kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; }

template() {
  log "creating template database $TPL (migrations, demo seed, closed periods frozen)"
  dropdb --if-exists --force "$TPL"
  createdb "$TPL"
  local tlog="$work/template.log"
  start_jvm "$TPL" 1 "$tlog" -Dbench.closePeriods=true
  for _ in $(seq 1 240); do
    grep -qE "Froze [0-9]+ closed period|Closing ended periods failed" "$tlog" && break
    sleep 0.5
  done
  stop_jvm
  grep -q "Closing ended periods failed" "$tlog" && { echo "period closing failed; see $tlog" >&2; exit 1; }
  if [ "${BENCH_LINK_ACCOUNTS:-1}" = "1" ]; then
    # Benchmark fixture: the demo seed links no live-tool account, so the scheduler's calc jobs (extra-work
    # detection, Jira hygiene) would process nobody. Link one synthetic Jira account per person, as production does.
    psql -d "$TPL" -v ON_ERROR_STOP=1 -qtAc "
      INSERT INTO external_accounts (id, person_id, tool, tool_account_id, login, display_name, email, is_bot,
                                     first_seen_at, created_at, updated_at, linked_by_alias)
      SELECT gen_random_uuid(), p.id, 'jira', 'bench-' || row_number() OVER (ORDER BY p.id),
             'bench-' || row_number() OVER (ORDER BY p.id), NULL, NULL, false, now(), now(), now(), false
      FROM people p" >/dev/null
    log "fixture: linked $(psql -d "$TPL" -tAc "SELECT count(*) FROM external_accounts") synthetic jira account(s)"
  fi
  log "template ready: $(psql -d "$TPL" -tAc "SELECT count(*) FROM calc_snapshots" 2>/dev/null || echo '?') snapshot row(s)"
}

env_json() {
  local out="$1" n="$2"
  node -e '
    const os = require("os"), [out, n, heap, pool, today, commit, patch, jv, pg] = process.argv.slice(1);
    require("fs").writeFileSync(out, JSON.stringify({
      httpInstances: +n, schedulerInstances: 1, heap, dbPoolSize: +pool, pulseToday: today, commit, patchSha256: patch,
      jvmFlags: `-Xms${heap} -Xmx${heap} -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:StartFlightRecording(settings=default) -Xlog:gc*`,
      java: jv, postgres: pg, cpus: os.cpus().length, cpuModel: os.cpus()[0].model, memGb: +(os.totalmem() / 2 ** 30).toFixed(1),
      kernel: os.release(), node: process.version, date: new Date().toISOString() }, null, 1));
  ' "$out" "$n" "$HEAP" "$POOL" "$TODAY" "$(git -C "$src" rev-parse HEAD)" \
    "$(sha256sum "$here/instrumentation.patch" | cut -c1-16)" "$(java -version 2>&1 | head -1)" "$(psql -d postgres -tAc 'SHOW server_version')"
}

case "${1:-}" in
  build) build; exit 0 ;;
  template) [ -f "$jar" ] || build; template; exit 0 ;;
  A) n=1 ;; B) n=2 ;; C) n=4 ;; D) n=8 ;;
  *) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
config="$1"; run="${2:?run number}"
out="$here/results/$config/run-$run"
rm -rf "$out"; mkdir -p "$out"

[ -f "$jar" ] || build
[ -n "$(psql -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname = '$TPL'")" ] || template

log "config $config ($n HTTP + 1 scheduler), run $run -> ${out#$repo/}"
dropdb --if-exists --force "$RUNDB"
createdb -T "$TPL" "$RUNDB"
env_json "$out/env.json" "$n"

start_jvm "$RUNDB" "$n" "$out/app.log" \
  -XX:StartFlightRecording=name=bench,settings=default,filename="$out/recording.jfr" -Xlog:gc*:file="$out/gc.log"
trap stop_jvm EXIT
jstat -gcutil "$pid" 1000 > "$out/jstat.log" 2>&1 &
jstat_pid=$!

BENCH_DB="$RUNDB" node "$here/bench.mjs" --port "$PORT" --pid "$pid" --out "$out" --config "$config" --run "$run" > "$out/bench.log" 2>&1 \
  || { echo "bench failed; see $out/bench.log" >&2; tail -5 "$out/bench.log" >&2; kill "$jstat_pid"; exit 1; }

jcmd "$pid" JFR.dump name=bench filename="$out/recording.jfr" > /dev/null
kill "$jstat_pid" 2>/dev/null || true
stop_jvm; trap - EXIT
jfr print --json --events jdk.GarbageCollection "$out/recording.jfr" > "$out/jfr-gc.json" 2>/dev/null || true
jfr summary "$out/recording.jfr" > "$out/jfr-summary.txt" 2>/dev/null || true
log "done: $(grep -c . "$out/latency.csv") latency rows; $(grep -E '^[0-9:]+ (S|P)' "$out/bench.log" | wc -l) phases"
