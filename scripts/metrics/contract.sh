#!/usr/bin/env bash
# Prints the "Contract changes" Markdown section: the ABI dumps (<module>/api/**) and dependency lockfiles (*.lockfile)
# that differ between two commits, with their numstat (at most 100 rows) and a diff cut at 300 lines or 30000 bytes.
# Usage: contract.sh <base-sha> <head-sha>; exits 2 when a given commit is not in the clone.
set -euo pipefail
BASE="${1:-}"
HEAD="${2:-}"
MAX_FILES=100
MAX_LINES=300
MAX_BYTES=30000
PATHS=(':(glob)*/api/**' ':(glob)**/*.lockfile')

printf '### Contract changes\n\n'
if [ -z "$BASE" ] || [ -z "$HEAD" ]; then
  printf '**Notice:** Contract changes were not computed: the base or head commit is unknown.\n'
  exit 0
fi
for REF in "$BASE" "$HEAD"; do
  if ! git rev-parse --quiet --verify "$REF^{commit}" > /dev/null; then
    echo "::error::contract.sh: commit $REF is not in this clone" >&2
    exit 2
  fi
done

NUMSTAT=$(git diff --no-ext-diff --no-renames --numstat "$BASE" "$HEAD" -- "${PATHS[@]}")
if [ -z "$NUMSTAT" ]; then
  printf 'none\n'
  exit 0
fi
FILES=$(wc -l <<< "$NUMSTAT")
printf '| File | + | − |\n|---|---:|---:|\n'
while IFS=$'\t' read -r ADDED DELETED FILE; do
  printf "| \`%s\` | %s | %s |\n" "$FILE" "$ADDED" "$DELETED"
done < <(head -n "$MAX_FILES" <<< "$NUMSTAT")
if [ "$FILES" -gt "$MAX_FILES" ]; then
  printf '| … %d more files | | |\n' "$((FILES - MAX_FILES))"
fi

DIFF=$(git diff --no-ext-diff --no-renames --no-color "$BASE" "$HEAD" -- "${PATHS[@]}")
TOTAL=$(wc -l <<< "$DIFF")
SHOWN_DIFF=$(LC_ALL=C awk -v lines="$MAX_LINES" -v bytes="$MAX_BYTES" \
  'NR > lines { exit } { size += length($0) + 1; if (size > bytes) exit; print }' <<< "$DIFF")
SHOWN=0
if [ -n "$SHOWN_DIFF" ]; then SHOWN=$(wc -l <<< "$SHOWN_DIFF"); fi
printf '\n<details><summary>diff</summary>\n\n````diff\n'
if [ -n "$SHOWN_DIFF" ]; then printf '%s\n' "$SHOWN_DIFF"; fi
printf '````\n'
if [ "$TOTAL" -gt "$SHOWN" ]; then
  printf '\nTruncated: %d of %d lines shown.\n' "$SHOWN" "$TOTAL"
fi
printf '\n</details>\n'
