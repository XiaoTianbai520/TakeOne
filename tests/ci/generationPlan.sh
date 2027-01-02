#!/usr/bin/env bash
set -euo pipefail
# 只改临时副本和临时指纹。实际检出只用于比较同一批输入的结果。
sandbox=$(mktemp -d)
trap 'rm -rf "$sandbox"' EXIT
repo="$sandbox/source"
migrations=apps/server/src/main/resources/db/migration
sql="$repo/$migrations"
server=apps/server/src/main/java/com/toonflow/server
mkdir -p "$sql" "$repo/apps/web"
cp -R apps/server/src/main/java "$repo/apps/server/src/main/"
cp apps/server/src/main/resources/application.yml "$sql/../.."
cp -R apps/web/src "$repo/apps/web/"
plan() { bash deploy/migrationPlan.sh "$sql" "$sandbox/approved" "$repo"; }

baseline() {
    local first
    first=$(plan)
    [[ $first =~ ^none:([a-f0-9]{64})$ ]]
    echo "${BASH_REMATCH[1]}" > "$sandbox/approved"
    [[ $(plan) == unchanged ]]
}

reject_missing() {
    mv "$repo/$1" "$sandbox/old"
    if plan > "$sandbox/output" 2> "$sandbox/error"; then
        echo "缺少 $1 仍能生成指纹" >&2
        exit 1
    fi
    [[ ! -s "$sandbox/output" ]]
    mv "$sandbox/old" "$repo/$1"
}

check_input() {
    local file changed
    for file in "$@"; do
        cp "$repo/$file" "$sandbox/old"
        echo 'changed' >> "$repo/$file"
        changed=$(plan)
        if [[ ! $changed =~ ^([a-f0-9]{64}):([a-f0-9]{64})$ || ${BASH_REMATCH[1]} == "${BASH_REMATCH[2]}" ]]; then
            echo "修改 $file 未改变审批指纹" >&2
            exit 1
        fi
        mv "$sandbox/old" "$repo/$file"
        reject_missing "$file"
    done
    [[ $(plan) == unchanged ]]
}

# V128 可以独立核验，无需任何固定批次入口。
cp "$migrations/V128__generation_request.sql" "$sql/"
controller="$server/agent/controller/FixedBatchController.java"
mv "$repo/$controller" "$sandbox/controller"
baseline
check_input "$server"/media/service/{GenerationContent,GenerationRequests,GenerationRequestStore,GenerationInputs,MediaTaskService,CanvasDelivery}.java \
    "$server"/media/{controller/MediaGenerationController,entity/MediaGenerationTask,mapper/MediaGenerationTaskMapper}.java \
    apps/web/src/canvas/{generationRecovery,generationTask}.ts
mv "$sandbox/controller" "$repo/$controller"

# V129 同时保留 V128 的请求身份和存量恢复保护。
cp "$migrations/V129__confirmed_generation.sql" "$sql/"
[[ $(plan) =~ ^[a-f0-9]{64}:[a-f0-9]{64}$ ]]
rm "$sandbox/approved"
baseline
check_input "$server"/media/service/{GenerationContent,GenerationRequests,GenerationRequestStore,GenerationPlan,PlanRunner}.java \
    "$controller" "$server"/agent/tools/{ReviewReceipt,ReviewTools,Storyboard,StoryboardReview}.java \
    "$server"/agent/{runtime/AgentExecutionService,runtime/AgentSessionService,entity/AgentMessage}.java \
    "$server"/{proxy/WorkspaceGuard,service/workspace/ProjectAccessService}.java \
    apps/web/src/assistant/reviewAction.tsx apps/web/src/canvas/generationRecovery.ts
reject_missing "$migrations/V128__generation_request.sql"

# 完整迁移树与真实检出应产生同一指纹，未来版本也不得丢失前序门禁。
cp -R "$migrations/." "$sql/"
rm "$sandbox/approved"
baseline
actual=$(bash deploy/migrationPlan.sh "$PWD/$migrations" "$sandbox/approved" "$PWD")
[[ $actual == unchanged ]]
echo '-- fixture only' > "$sql/V9999__fixture.sql"
[[ $(plan) =~ ^[a-f0-9]{64}:[a-f0-9]{64}$ ]]
rm "$sandbox/approved"
baseline
reject_missing "$migrations/V129__confirmed_generation.sql"
check_input "$controller" "$server/media/service/GenerationRequestStore.java"
