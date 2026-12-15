#!/usr/bin/env bash
# Full matrix: configs A B C D (1, 2, 4, 8 HTTP instances), RUNS runs each [3], interleaved by run so
# slow drift on the machine spreads across configs. Then aggregates. Usage: matrix.sh [configs...]
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
configs=("${@:-A B C D}"); configs=(${configs[@]})
for run in $(seq 1 "${RUNS:-3}"); do
  for c in "${configs[@]}"; do
    "$here/run.sh" "$c" "$run"
  done
done
node "$here/analyze.mjs"
