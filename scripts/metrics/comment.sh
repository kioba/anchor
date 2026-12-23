#!/usr/bin/env bash
# Creates or updates the single metrics comment on a pull request. gate.py keeps the report under the limit; a report
# that still exceeds it is replaced by its headline and a link to the run, so the comment never ends inside a block.
# Usage: comment.sh <pr-number> <markdown-file>
set -euo pipefail
PR="$1"
FILE="$2"
MARKER='<!-- anchor-metrics -->'
LIMIT=60000
if [ "$(wc -c < "$FILE")" -le "$LIMIT" ]; then
  REPORT=$(cat "$FILE")
else
  REPORT="$(head -n 1 "$FILE")

The report is too long for a PR comment; read it in the job summary of $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID."
fi
BODY="$MARKER
$REPORT"
IDS=$(gh api --paginate "repos/$GITHUB_REPOSITORY/issues/$PR/comments" \
  --jq ".[] | select(.user.login == \"github-actions[bot]\" and (.body | startswith(\"$MARKER\"))) | .id")
ID="${IDS%%$'\n'*}"
if [ -n "$ID" ]; then
  gh api -X PATCH "repos/$GITHUB_REPOSITORY/issues/comments/$ID" -f body="$BODY" > /dev/null
else
  gh pr comment "$PR" --repo "$GITHUB_REPOSITORY" --body "$BODY" > /dev/null
fi
