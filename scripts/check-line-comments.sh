#!/usr/bin/env bash
# Fails when a tracked Kotlin source contains a // line comment. Code is documented with KDoc only.
# A match is a // at line start or after whitespace, so URLs such as https://x are not flagged.
# Lines starting with '*' are KDoc.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
MATCHES=$(git grep -n -I -E '(^|[[:space:]])//' -- '*.kt' | grep -v -E '^[^:]+:[0-9]+:[[:space:]]*\*' || true)
if [ -n "$MATCHES" ]; then
  printf '%s\n' "$MATCHES"
  echo "::error::Line comments (//) found. Move real rationale into KDoc on the declaration, or delete the comment. If a match is inside a string literal, adjust the guard."
  exit 1
fi
echo "No line comments in Kotlin sources."
