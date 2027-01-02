#!/usr/bin/env bash
set -euo pipefail
# 在临时副本验证仅修改请求摘要或恢复格式也会改变审批指纹。正式源码和线上指纹保持只读。
sandbox=$(mktemp -d)
trap 'rm -rf "$sandbox"' EXIT
repo="$sandbox/source"
sql="$repo/apps/server/src/main/resources/db/migration"
mkdir -p "$sql" "$repo/apps/web"
cp -R apps/server/src/main/java "$repo/apps/server/src/main/"
cp apps/server/src/main/resources/application.yml "$sql/../.."
cp apps/server/src/main/resources/db/migration/V128__generation_request.sql "$sql/"
cp apps/server/src/main/resources/db/migration/V129__confirmed_generation.sql "$sql/"
cp -R apps/web/src "$repo/apps/web/"
plan() { bash deploy/migrationPlan.sh "$sql" "$sandbox/approved" "$repo"; }
first=$(plan)
[[ $first =~ ^none:([a-f0-9]{64})$ ]]
echo "${BASH_REMATCH[1]}" > "$sandbox/approved"
[[ $(plan) == unchanged ]]
for file in apps/server/src/main/java/com/toonflow/server/media/service/GenerationContent.java \
            apps/server/src/main/java/com/toonflow/server/media/service/GenerationPlan.java \
            apps/server/src/main/java/com/toonflow/server/media/service/PlanRunner.java \
            apps/server/src/main/java/com/toonflow/server/agent/tools/GenerationAuthorizationGate.java \
            apps/web/src/canvas/generationRecovery.ts; do
    cp "$repo/$file" "$sandbox/old"
    echo "// changed" >> "$repo/$file"
    [[ $(plan) =~ ^[a-f0-9]{64}:[a-f0-9]{64}$ ]]
    mv "$sandbox/old" "$repo/$file"
done
[[ $(plan) == unchanged ]]
