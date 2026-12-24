#!/usr/bin/env bash
set -euo pipefail
old=none
if [[ -e "$2" ]]; then
    old=$(cat "$2")
    [[ "$old" =~ ^[a-f0-9]{64}$ ]] || exit 1
fi
cd "$1"
[[ -n "$(find . -type f -name '*.sql' -print -quit)" ]]
new=$(find . -type f -name '*.sql' -printf '%P\0' | LC_ALL=C sort -z |
    xargs -0 sha256sum -- | sha256sum | cut -d' ' -f1)
if [[ "$old" == "$new" ]]; then
    echo unchanged
else
    echo "$old:$new"
fi
