#!/usr/bin/env bash
# Fails when a tracked Kotlin source contains a // line comment. Code is documented with KDoc only.
# A // that follows ':' (a URL) is not a comment; lines starting with '*' are KDoc.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
MATCHES=$(git grep -n -I -E '(^|[[:space:]])//' -- '*.kt' | grep -v -E '^[^:]+:[0-9]+:[[:space:]]*\*' || true)
if [ -n "$MATCHES" ]; then
  printf '%s\n' "$MATCHES"
  echo "::error::Line comments (//) found. Move what matters into KDoc on the declaration, or delete them."
  exit 1
fi
echo "No line comments in Kotlin sources."
