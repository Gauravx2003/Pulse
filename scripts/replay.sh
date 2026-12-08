#!/usr/bin/env bash
# Runs Pulse against recorded Jira and TFS answers instead of the office servers: to work without office
# access (from home) and to try mapping changes with full syncs in a loop. It works on pulse_replay, a pg_dump
# copy of pulse_live: the live database, the live server (scripts/live.sh on 8090/5175) and its connections
# are never changed.
#
# Usage: scripts/replay.sh [--snapshot] [--record[=jira|tfs]] [--build]
#   --snapshot  copy pulse_live into pulse_replay again (pg_dump into .pulse/pulse_live.dump, then restore).
#               Done on the first run anyway. Sign in with your pulse_live Admin account. A copy newer than
#               the recording reads no issues on Sync now; a full read takes issues back to the recording.
#   --record    record instead of replay, on the office network: each proxy forwards to its office server
#               (the URL saved in pulse_live) and stores every answer, Jira in .pulse/jira-cache/, TFS in
#               .pulse/tfs-cache/. Click Sync now once per tool (Jira: a full read, about 15 minutes at
#               Jira's pace; TFS: its cursor in pulse_replay is cleared first, so it is a full read too);
#               after that, run without --record. --record=jira or --record=tfs records that tool only and
#               replays the other from its cache.
#   --build     rebuild the backend jar first (after changing the mapping)
#
# Replay: scripts/jira-replay.mjs answers from .pulse/jira-cache/ as live Jira would (no network, no page
# pause): Sync now and the scheduled sync read only the recorded issues updated since the cursor, and a full
# read (a new mapping version, or asked for) reads the whole recording. The field catalogue is written to
# .pulse/jira-fields.json from the field ids live syncs stored in pulse_live, so changelog items keep them.
# scripts/tfs-replay.mjs answers from .pulse/tfs-cache/ the same way, matching requests without their time
# parameters, so every TFS sync (incremental or full) gets the recorded answers. A tool with no connection in
# pulse_live, or with no cache when replaying, is left alone (it can't sync off the office network).
# Settings (environment, defaults in brackets): DB_HOST [localhost], DB_PORT [5432], DB_USER [pulse],
# DB_PASSWORD [pulse_secret_dev], API_PORT [8091], WEB_PORT [5176], REPLAY_PORT [8095, Jira],
# TFS_REPLAY_PORT [8096]. The key in .pulse/live-secret-key decrypts the copied Jira token and TFS PAT (sent
# to the office servers only while recording). .pulse/tfs-trust.pem, when present, is trusted while recording
# TFS. The dump and the caches hold real employee data: keep them on this machine and never share them.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"

snapshot=false
record_jira=false
record_tfs=false
build=false

for arg in "$@"; do
  case "$arg" in
    --snapshot) snapshot=true ;;
    --record) record_jira=true; record_tfs=true ;;
    --record=jira) record_jira=true ;;
    --record=tfs) record_tfs=true ;;
    --build) build=true ;;
    -h|--help) sed -n '2,36p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $arg (use --snapshot, --record[=jira|tfs], --build or --help)" >&2; exit 2 ;;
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
TFS_REPLAY_PORT="${TFS_REPLAY_PORT:-8096}"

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

# the office servers are read from the live connections (only the URLs; the token and PAT stay encrypted)
jira_url="$(pg "$LIVE_DB" -c "SELECT config->>'baseUrl' FROM integration_connections WHERE tool = 'jira'")"
tfs_url="$(pg "$LIVE_DB" -c "SELECT config->>'collectionUrl' FROM integration_connections WHERE tool = 'tfs'")"

# which tools run through a proxy: recording needs the connection, replaying also the cache
use_jira=false
use_tfs=false
if [ -n "$jira_url" ]; then
  if $record_jira || [ -d "$root/.pulse/jira-cache" ]; then use_jira=true; else echo "Jira: nothing recorded yet (scripts/replay.sh --record=jira on the office network); left alone"; fi
elif $record_jira; then
  echo "No Jira connection in $LIVE_DB" >&2; exit 1
fi
if [ -n "$tfs_url" ]; then
  if $record_tfs || [ -d "$root/.pulse/tfs-cache" ]; then use_tfs=true; else echo "TFS: nothing recorded yet (scripts/replay.sh --record=tfs on the office network); left alone"; fi
elif $record_tfs; then
  echo "No TFS connection in $LIVE_DB" >&2; exit 1
fi
$use_jira || $use_tfs || { echo "Nothing to replay: run scripts/replay.sh --record once on the office network" >&2; exit 1; }

# the copy talks to the proxies; clearing the running lock lets a copied mid-sync state start again
if $use_jira; then
  pg pulse_replay -c "UPDATE integration_connections SET config = jsonb_set(config, '{baseUrl}', to_jsonb('http://127.0.0.1:$REPLAY_PORT'::text)) WHERE tool = 'jira'"
fi
if $use_tfs; then
  # the collection path (such as /Motadata) stays: the proxy passes it through to the office origin
  pg pulse_replay -c "UPDATE integration_connections SET config = jsonb_set(config, '{collectionUrl}', to_jsonb(regexp_replace(config->>'collectionUrl', '^https?://[^/]+', 'http://127.0.0.1:$TFS_REPLAY_PORT'))) WHERE tool = 'tfs'"
  if $record_tfs; then
    # no cursor: the next Sync now is a full read, so the recording holds the whole configured scope
    pg pulse_replay -c "UPDATE sync_state SET cursor = NULL, full_cursor = NULL, full_cursor_version = NULL WHERE tool = 'tfs'"
  fi
fi
pg pulse_replay -c "UPDATE sync_state SET status = 'succeeded' WHERE status = 'running'"

jar="$root/backend/target/pulse-backend-1.0.0-SNAPSHOT-fat.jar"

if $build || [ ! -f "$jar" ]; then
  echo "Building the backend"
  mvn -q -f "$root/backend/pom.xml" package -DskipTests
fi

jira_pid=""
tfs_pid=""
backend_pid=""
log="$root/backend/target/replay-backend.log"

stop() {
  for pid in "$backend_pid" "$jira_pid" "$tfs_pid"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      wait "$pid" 2>/dev/null || true
    fi
  done
}

trap stop EXIT INT TERM

if $use_jira && $record_jira; then
  node "$root/scripts/jira-replay.mjs" record --target "$jira_url" --port "$REPLAY_PORT" &
  jira_pid=$!
elif $use_jira; then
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
  jira_pid=$!
fi

if $use_tfs && $record_tfs; then
  tfs_origin="$(printf '%s' "$tfs_url" | sed -E 's#^(https?://[^/]+).*#\1#')"
  tfs_ca=()
  [ -s "$root/.pulse/tfs-trust.pem" ] && tfs_ca=(--ca "$root/.pulse/tfs-trust.pem")
  node "$root/scripts/tfs-replay.mjs" record --target "$tfs_origin" --port "$TFS_REPLAY_PORT" "${tfs_ca[@]}" &
  tfs_pid=$!
elif $use_tfs; then
  node "$root/scripts/tfs-replay.mjs" replay --port "$TFS_REPLAY_PORT" &
  tfs_pid=$!
fi

echo "Starting the backend on :$API_PORT (database pulse_replay, log backend/target/replay-backend.log)"

# loopback is allowed for the proxy only in this development run; no page pause on a local replay
env -u PULSE_TODAY \
  PORT="$API_PORT" \
  PULSE_PROFILE=development \
  PULSE_DEMO_SEED=false \
  PULSE_LIVE_ALLOW_LOOPBACK=true \
  PULSE_JIRA_PAGE_PAUSE_MS="$($record_jira && echo 1500 || echo 0)" \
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

describe() { # tool, used, recording
  if ! $2; then echo "$1: not connected through a proxy"; elif $3; then echo "$1: recording the office server (Sync now once)"; else echo "$1: recorded answers, no network"; fi
}

cat <<EOF

Pulse on recorded answers: http://localhost:$WEB_PORT  (database pulse_replay)
  $(describe Jira $use_jira $record_jira)
  $(describe TFS $use_tfs $record_tfs)
Sign in with your pulse_live Admin account, then Integrations → the tool → Sync now.
$($record_jira || $record_tfs && echo "When the syncs are done, stop with Ctrl+C and run scripts/replay.sh (no --record)." || echo "Sync now reads the recorded answers; Jira reads the issues updated since the cursor, as on live.")
Ctrl+C stops the proxies, the backend and the web server.

EOF

cd "$root/frontend"

PULSE_API_TARGET="http://localhost:$API_PORT" npx vite --port "$WEB_PORT" --strictPort
