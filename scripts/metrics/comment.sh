#!/usr/bin/env bash
# Creates or updates the single metrics comment on a pull request.
# Usage: comment.sh <pr-number> <markdown-file>
set -euo pipefail
PR="$1"
FILE="$2"
MARKER='<!-- anchor-metrics -->'
BODY="$MARKER
$(head -c 60000 "$FILE")"
IDS=$(gh api --paginate "repos/$GITHUB_REPOSITORY/issues/$PR/comments" \
  --jq ".[] | select(.user.login == \"github-actions[bot]\" and (.body | startswith(\"$MARKER\"))) | .id")
ID="${IDS%%$'\n'*}"
if [ -n "$ID" ]; then
  gh api -X PATCH "repos/$GITHUB_REPOSITORY/issues/comments/$ID" -f body="$BODY" > /dev/null
else
  gh pr comment "$PR" --repo "$GITHUB_REPOSITORY" --body "$BODY" > /dev/null
fi
