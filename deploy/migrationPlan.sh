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
# V128 起，登记摘要和重试资格的解释发生变化时也要求审批。
if [[ -f "$sql/V128__generation_request.sql" ]]; then
    inputs+=("$server"/media/service/{GenerationContent,GenerationRequests,GenerationRequestStore,GenerationInputs}.java
        apps/web/src/canvas/generationRecovery.ts)
fi
if [[ -f "$sql/V129__confirmed_generation.sql" ]]; then
    inputs+=("$server"/media/service/{GenerationPlan,PlanRunner}.java "$server/agent/tools/GenerationAuthorizationGate.java")
fi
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
