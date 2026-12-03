#!/usr/bin/env bash
# Runs Pulse against recorded Jira answers instead of the office Jira, to try mapping changes with full syncs
# in a loop. It works on pulse_replay, a pg_dump copy of pulse_live: the live database, the live server
# (scripts/live.sh on 8090/5175) and its connection are never changed.
#
# Usage: scripts/replay.sh [--snapshot] [--record] [--build]
#   --snapshot  copy pulse_live into pulse_replay again (pg_dump into .pulse/pulse_live.dump, then restore).
#               Done on the first run anyway. Sign in with your pulse_live Admin account. A copy newer than
#               the recording reads no issues on Sync now; a full read takes issues back to the recording.
#   --record    record instead of replay: the proxy forwards to the office Jira (the Base URL saved in
#               pulse_live) and stores every answer in .pulse/jira-cache/. Click Sync now once (a full read,
#               about 15 minutes at Jira's pace); after that, run without --record.
#   --build     rebuild the backend jar first (after changing the mapping)
#
# Replay: scripts/jira-replay.mjs answers from .pulse/jira-cache/ as live Jira would (no network, no page
# pause): Sync now and the scheduled sync read only the recorded issues updated since the cursor, and a full
# read (a new mapping version, or asked for) reads the whole recording. The field catalogue is written to
# .pulse/jira-fields.json from the field ids live syncs stored in pulse_live, so changelog items keep them. Settings (environment, defaults in brackets): DB_HOST [localhost], DB_PORT [5432], DB_USER
# [pulse], DB_PASSWORD [pulse_secret_dev], API_PORT [8091], WEB_PORT [5176], REPLAY_PORT [8095]. The key in
# .pulse/live-secret-key decrypts the copied Jira token (sent to Jira only while recording).
# The dump and the cache hold real employee data: keep them on this machine and never share them.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"

snapshot=false
record=false
build=false

for arg in "$@"; do
  case "$arg" in
    --snapshot) snapshot=true ;;
    --record) record=true ;;
    --build) build=true ;;
    -h|--help) sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $arg (use --snapshot, --record, --build or --help)" >&2; exit 2 ;;
  esac
done

export DB_HOST="${DB_HOST:-localhost}"
export DB_PORT="${DB_PORT:-5432}"
export DB_USER="${DB_USER:-pulse}"
export DB_PASSWORD="${DB_PASSWORD:-pulse_secret_dev}"
export DB_NAME=pulse_replay

LIVE_DB="${PULSE_LIVE_DB:-pulse_live}"
API_PORT="${API_PORT:-8091}"
WEB_PORT="${WEB_PORT:-5176}"
REPLAY_PORT="${REPLAY_PORT:-8095}"

for tool in java mvn node npm psql pg_dump pg_restore curl; do
  command -v "$tool" >/dev/null || { echo "Missing '$tool'" >&2; exit 1; }
done

key_file="$root/.pulse/live-secret-key"
[ -s "$key_file" ] || { echo "No $key_file: start scripts/live.sh and connect Jira first" >&2; exit 1; }
export PULSE_SECRET_KEY="$(cat "$key_file")"

pg() {
  local db="$1"; shift
  PGPASSWORD="$DB_PASSWORD" PGOPTIONS='--client-min-messages=warning' psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$db" -v ON_ERROR_STOP=1 -qtA "$@"
}

if [ -z "$(pg postgres -c "SELECT 1 FROM pg_database WHERE datname = 'pulse_replay'")" ]; then
  snapshot=true
fi

if $snapshot; then
  dump="$root/.pulse/pulse_live.dump"
  echo "Copying $LIVE_DB into pulse_replay"
  (umask 077 && PGPASSWORD="$DB_PASSWORD" pg_dump -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -Fc -f "$dump" "$LIVE_DB")
  pg postgres -c "DROP DATABASE IF EXISTS pulse_replay WITH (FORCE)"
  pg postgres -c "CREATE DATABASE pulse_replay"
  PGPASSWORD="$DB_PASSWORD" pg_restore -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d pulse_replay --no-owner "$dump"
fi

# the office Jira is read from the live connection (only the URL; the token stays encrypted)
jira_url="$(pg "$LIVE_DB" -c "SELECT config->>'baseUrl' FROM integration_connections WHERE tool = 'jira'")"
[ -n "$jira_url" ] || { echo "No Jira connection in $LIVE_DB" >&2; exit 1; }

# the copy talks to the proxy; clearing the running lock lets a copied mid-sync state start again
pg pulse_replay -c "UPDATE integration_connections SET config = jsonb_set(config, '{baseUrl}', to_jsonb('http://127.0.0.1:$REPLAY_PORT'::text)) WHERE tool = 'jira'"
pg pulse_replay -c "UPDATE sync_state SET status = 'succeeded' WHERE status = 'running'"

jar="$root/backend/target/pulse-backend-1.0.0-SNAPSHOT-fat.jar"

if $build || [ ! -f "$jar" ]; then
  echo "Building the backend"
  mvn -q -f "$root/backend/pom.xml" package -DskipTests
fi

proxy_pid=""
backend_pid=""
log="$root/backend/target/replay-backend.log"

stop() {
  for pid in "$backend_pid" "$proxy_pid"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      wait "$pid" 2>/dev/null || true
    fi
  done
}

trap stop EXIT INT TERM

if $record; then
  node "$root/scripts/jira-replay.mjs" record --target "$jira_url" --port "$REPLAY_PORT" &
else
  [ -d "$root/.pulse/jira-cache" ] || { echo "Nothing recorded yet: run scripts/replay.sh --record once" >&2; exit 1; }
  # the field catalogue live syncs used: each custom field name with the id stored on its changelog items,
  # plus the connection's configured fields (for Test connection's proposals)
  fields="$root/.pulse/jira-fields.json"
  (umask 077 && pg "$LIVE_DB" > "$fields" <<'SQL'
WITH cfg AS (SELECT config FROM integration_connections WHERE tool = 'jira'),
pairs AS (
  SELECT DISTINCT ON (field_id) field_id AS id, field AS name FROM issue_events
  WHERE field_id IS NOT NULL ORDER BY field_id, synced_at DESC NULLS LAST
),
named AS (
  SELECT id, name FROM pairs
  UNION ALL
  SELECT cfg.config->>'storyPointsField', 'Story Points' FROM cfg
  WHERE cfg.config->>'storyPointsField' IS NOT NULL AND cfg.config->>'storyPointsField' NOT IN (SELECT id FROM pairs)
)
SELECT coalesce(jsonb_agg(jsonb_build_object(
  'id', n.id, 'name', n.name, 'custom', true, 'navigable', true, 'searchable', true, 'clauseNames', jsonb_build_array(n.name),
  'schema', CASE
    WHEN n.id = cfg.config->>'sprintField' THEN jsonb_build_object('type', 'array', 'items', 'string', 'custom', 'com.pyxis.greenhopper.jira:gh-sprint')
    WHEN n.id = cfg.config->>'storyPointsField' THEN jsonb_build_object('type', 'number', 'custom', 'com.atlassian.jira.plugin.system.customfieldtypes:float')
    WHEN n.id IN (cfg.config->>'devStartField', cfg.config->>'devEndField', cfg.config->>'qaStartField', cfg.config->>'qaEndField')
      THEN jsonb_build_object('type', 'datetime', 'custom', 'com.atlassian.jira.plugin.system.customfieldtypes:datetime')
    ELSE jsonb_build_object('type', 'string')
  END) ORDER BY n.id), '[]'::jsonb)
FROM named n, cfg
SQL
  )
  node "$root/scripts/jira-replay.mjs" replay --port "$REPLAY_PORT" --fields "$fields" &
fi
proxy_pid=$!

echo "Starting the backend on :$API_PORT (database pulse_replay, log backend/target/replay-backend.log)"

# loopback is allowed for the proxy only in this development run; no page pause on a local replay
env -u PULSE_TODAY \
  PORT="$API_PORT" \
  PULSE_PROFILE=development \
  PULSE_DEMO_SEED=false \
  PULSE_LIVE_ALLOW_LOOPBACK=true \
  PULSE_JIRA_PAGE_PAUSE_MS="$($record && echo 1500 || echo 0)" \
  PULSE_APP_URL="http://localhost:$WEB_PORT" \
  java -jar "$jar" > "$log" 2>&1 &
backend_pid=$!

for _ in $(seq 1 120); do
  curl -fs "http://localhost:$API_PORT/health" >/dev/null 2>&1 && break
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    echo "The backend stopped while starting:" >&2
    tail -n 20 "$log" >&2
    exit 1
  fi
  sleep 1
done

curl -fs "http://localhost:$API_PORT/health" >/dev/null || { echo "The backend did not answer /health in 2 minutes" >&2; exit 1; }

cat <<EOF

Pulse on $($record && echo "the office Jira, recording" || echo "recorded Jira answers"): http://localhost:$WEB_PORT  (database pulse_replay)
Sign in with your pulse_live Admin account, then Integrations → Jira Software → Sync now.
$($record && echo "When the sync is done, stop with Ctrl+C and run scripts/replay.sh (no --record)." || echo "Sync now reads the recorded issues updated since the cursor, as on live; a full read replays the whole recording.")
Ctrl+C stops the proxy, the backend and the web server.

EOF

cd "$root/frontend"

PULSE_API_TARGET="http://localhost:$API_PORT" npx vite --port "$WEB_PORT" --strictPort
