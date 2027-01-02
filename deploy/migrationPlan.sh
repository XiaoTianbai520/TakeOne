#!/usr/bin/env bash
set -euo pipefail
old=none
if [[ -e "$2" ]]; then
    old=$(cat "$2")
    [[ "$old" =~ ^[a-f0-9]{64}$ ]] || exit 1
fi
# 使用仓库相对路径。缺少源码时拒绝生成仅覆盖 SQL 的正式审批指纹。
source_dir=$(realpath "$1")
cd "$3"
sql=apps/server/src/main/resources/db/migration
server=apps/server/src/main/java/com/toonflow/server
[[ "$source_dir" == "$(realpath "$sql")" && -n $(find "$sql" -name '*.sql' -print -quit) ]]
inputs=(
    apps/server/src/main/resources/application.yml "$server/StartupCheck.java" "$server/ToonflowServerApplication.java"
    "$server/service/settings" "$server/service/skill" "$server/service/workspacefile" "$server/service/workspace/WorkspaceTextCodec.java"
    "$server/media/controller/DeclarativeMediaProviderController.java" "$server/media/service/DeclarativeMediaProviderEngine.java"
    "$server/media/service/MediaInputs.java" "$server/service/asset/CanvasPlacementService.java"
    "$server/common/ModelFields.java" "$server/storage" "$server/service/asset/AssetMediaTypes.java"
    apps/web/src/lib/canvasDocument.ts apps/web/src/lib/canvasText.ts apps/web/src/canvas/files.ts
    apps/web/src/pages/workspace/canvasFile.ts apps/web/src/lib/workspaceFileClient.ts apps/web/src/settings
)
# 根据最高迁移版本累加输入。后续版本仍须保留历史 SQL 和对应的恢复逻辑。
latest=0
for migration in "$sql"/V*.sql; do
    if [[ ${migration##*/} =~ ^V([0-9]+)[_.] ]]; then
        version=$((10#${BASH_REMATCH[1]}))
        if (( version > latest )); then latest=$version; fi
    fi
done
generation=()
if (( latest >= 128 )); then
    # 请求身份、幂等键、任务持久化和画布恢复。
    generation+=("$sql/V128__generation_request.sql"
        "$server"/media/service/{GenerationContent,GenerationRequests,GenerationRequestStore,GenerationInputs,MediaTaskService,CanvasDelivery}.java
        "$server"/media/{controller/MediaGenerationController,entity/MediaGenerationTask,mapper/MediaGenerationTaskMapper}.java
        apps/web/src/canvas/{generationRecovery,generationTask}.ts)
fi
if (( latest >= 129 )); then
    # 固定批次由原会话编排回执授权，复用存量依赖调度和请求存储。
    generation+=("$sql/V129__confirmed_generation.sql"
        "$server"/media/service/{GenerationPlan,PlanRunner}.java
        "$server/agent/controller/FixedBatchController.java"
        "$server"/agent/tools/{ReviewTools,ReviewReceipt,Storyboard,StoryboardReview}.java
        "$server"/agent/{runtime/AgentExecutionService,runtime/AgentSessionService,entity/AgentMessage}.java
        "$server"/{proxy/WorkspaceGuard,service/workspace/ProjectAccessService}.java
        apps/web/src/assistant/reviewAction.tsx)
fi
for path in "${generation[@]}"; do
    if [[ ! -f "$path" || -L "$path" ]]; then
        echo "缺少迁移审批所需的常规文件: $path" >&2
        exit 1
    fi
    # SQL 已由下面的整树扫描纳入，不重复计入。
    if [[ $path != *.sql ]]; then inputs+=("$path"); fi
done
for path in "${inputs[@]}"; do [[ -e "$path" ]] || exit 1; done
new=$(
    find "$sql" "${inputs[@]}" -type f \( -name '*.sql' -o -name '*.java' -o -name '*.ts' -o -name '*.tsx' -o -name '*.json' -o -name '*.yml' \) -print0 |
        LC_ALL=C sort -z | xargs -0 sha256sum -- | sha256sum | cut -d' ' -f1
)
if [[ "$old" == "$new" ]]; then
    echo unchanged
else
    echo "$old:$new"
fi
