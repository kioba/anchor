#!/usr/bin/env bash
# Prints the "Contract changes" Markdown section: the ABI dumps (<module>/api/**) and dependency lockfiles (*.lockfile)
# that differ between two commits, with their numstat and a diff truncated to 300 lines.
# Usage: contract.sh <base-sha> <head-sha>; exits 2 when a given commit is not in the clone.
set -euo pipefail
BASE="${1:-}"
HEAD="${2:-}"
MAX_LINES=300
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
printf '| File | + | − |\n|---|---:|---:|\n'
while IFS=$'\t' read -r ADDED DELETED FILE; do
  printf "| \`%s\` | %s | %s |\n" "$FILE" "$ADDED" "$DELETED"
done <<< "$NUMSTAT"

DIFF=$(git diff --no-ext-diff --no-renames --no-color "$BASE" "$HEAD" -- "${PATHS[@]}")
TOTAL=$(wc -l <<< "$DIFF")
printf '\n<details><summary>diff</summary>\n\n````diff\n'
head -n "$MAX_LINES" <<< "$DIFF"
printf '````\n'
if [ "$TOTAL" -gt "$MAX_LINES" ]; then
  printf '\nTruncated: %d of %d lines shown.\n' "$MAX_LINES" "$TOTAL"
fi
printf '\n</details>\n'
