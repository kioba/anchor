#!/usr/bin/env bash
# Prints GitHub step outputs saying what the metrics workflow measures for a change.
# Usage: scope.sh <event-name> <base-sha> <head-ref>
set -euo pipefail
EVENT="$1"
BASE="$2"
HEAD="$3"

if [ "$EVENT" != "pull_request" ]; then
  printf 'bench=true\nbench_sources_changed=false\n'
  exit 0
fi

CHANGED=$(git diff --name-only "$BASE" "$HEAD")
BENCH_PATHS='^(anchor/(src/(commonMain|desktopMain|desktopBenchmark)/|build\.gradle\.kts$)|convention-plugins/|gradle/|build\.gradle\.kts$|settings\.gradle\.kts$|gradle\.properties$|scripts/metrics/|\.github/workflows/metrics\.yml$)'

if grep -qE "$BENCH_PATHS" <<< "$CHANGED"; then echo "bench=true"; else echo "bench=false"; fi
if grep -q '^anchor/src/desktopBenchmark/' <<< "$CHANGED"; then
  echo "bench_sources_changed=true"
else
  echo "bench_sources_changed=false"
fi
