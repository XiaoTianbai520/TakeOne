#!/usr/bin/env bash
set -euo pipefail
image=$1
docker run --rm --network none --entrypoint sh "$image" -ec '
    test -s /app/server.jar
    test -r /app/packages/skills/canvas/SKILL.md
    test -r /app/packages/skills/workflow/SKILL.md
    command -v curl >/dev/null
'
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
docker run --rm --network none --entrypoint cat "$image" /app/server.jar > "$tmp/backend.jar"
unzip -Z1 "$tmp/backend.jar" > "$tmp/entries"
grep -Fxq 'BOOT-INF/classes/db/migration/V1__takeOne.sql' "$tmp/entries"
if grep -q '^BOOT-INF/classes/static/' "$tmp/entries"; then
    echo 'backend image contains static Web assets' >&2
    exit 1
fi
