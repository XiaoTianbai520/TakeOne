#!/usr/bin/env bash
set -euo pipefail
generation_dir=$(realpath "$1")
old=none
if [[ -e "$2" ]]; then
    old=$(cat "$2")
    [[ "$old" =~ ^[a-f0-9]{64}$ ]] || exit 1
fi
cd "$1"
[[ -n "$(find . -type f -name '*.sql' -print -quit)" ]]
new=$(find . -type f -name '*.sql' -printf '%P\0' | LC_ALL=C sort -z |
    xargs -0 sha256sum -- | sha256sum | cut -d' ' -f1)
# 登记摘要和重试资格的解释发生变化时也要求切换审批。只使用仓库相对路径计算指纹。
if [[ -f "$generation_dir/V128__generation_request.sql" ]]; then
    root=${generation_dir%/apps/server/src/main/resources/db/migration}
    [[ "$root" != "$generation_dir" ]]
    service=apps/server/src/main/java/com/toonflow/server/media/service
    new=$(
        cd "$root"
        { printf '%s\n' "$new"
          sha256sum -- "$service"/{GenerationContent,GenerationRequests,GenerationRequestStore,GenerationInputs}.java \
              apps/web/src/canvas/generationRecovery.ts
        } | sha256sum | cut -d' ' -f1
    )
fi
if [[ "$old" == "$new" ]]; then
    echo unchanged
else
    echo "$old:$new"
fi
