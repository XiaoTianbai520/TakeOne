#!/usr/bin/env bash
set -euo pipefail
source deploy/site.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
NGINX_SITE="$tmp/site"
NGINX_LINK="$tmp/enabled/takeone.conf"
mkdir "$tmp/enabled" "$tmp/snapshot"
echo original > "$NGINX_SITE"
ln -s ../site "$NGINX_LINK"
echo other > "$tmp/enabled/neighbor"
snapshot_site "$tmp/snapshot"
enable_site deploy/nginx/takeone.conf
ln -s ../new "$tmp/enabled/new"
restore_site "$tmp/snapshot"
[[ $(readlink "$NGINX_LINK") == ../site && $(cat "$NGINX_SITE") == original ]]
[[ $(cat "$tmp/enabled/neighbor") == other && -L "$tmp/enabled/new" ]]

rm "$NGINX_LINK" "$NGINX_SITE"
mkdir "$tmp/empty"
snapshot_site "$tmp/empty"
enable_site deploy/nginx/takeone.conf
restore_site "$tmp/empty"
[[ ! -L "$NGINX_LINK" && ! -e "$NGINX_SITE" && -L "$tmp/enabled/new" ]]

# 同一个审批必须同时绑定 SQL 和读写格式，不能因检出目录变化产生差异。
repo="$tmp/repo"
sql="$repo/apps/server/src/main/resources/db/migration"
server="$repo/apps/server/src/main/java/com/toonflow/server"
mkdir -p "$sql/sub" "$server/storage" "$repo/apps/web/src/settings"
for file in "$sql/V1.sql" "$repo/apps/server/src/main/resources/application.yml" "$server/"{StartupCheck,ToonflowServerApplication}.java \
    "$repo/apps/web/src/settings/fields.json"  "$repo/apps/web/src/"{lib/canvasDocument.ts,lib/canvasText.ts,lib/workspaceFileClient.ts,canvas/files.ts,pages/workspace/canvasFile.ts} \
    "$server/"{service/settings/SettingsService,service/skill/SkillRepository,service/workspacefile/CanvasTextBindings,service/workspacefile/WorkspaceFileKinds,service/workspace/WorkspaceTextCodec,common/ModelFields,service/asset/AssetMediaTypes,media/service/MediaInputs,media/service/DeclarativeMediaProviderEngine,media/controller/DeclarativeMediaProviderController,service/asset/CanvasPlacementService}.java; do
    mkdir -p "$(dirname "$file")"
    echo v1 > "$file"
done
plan() { bash deploy/migrationPlan.sh "$sql" "$tmp/hash" "$repo"; }
initial=$(plan)
[[ $initial =~ ^none:([0-9a-f]{64})$ ]]
echo "${BASH_REMATCH[1]}" > "$tmp/hash"
[[ $(plan) == unchanged ]]
echo two > "$sql/sub/V2.sql"
[[ $(plan) =~ ^[0-9a-f]{64}:[0-9a-f]{64}$ ]]
rm "$sql/sub/V2.sql"
for file in "$repo/apps/server/src/main/resources/application.yml" "$repo/apps/web/src/settings/fields.json" \
    "$repo/apps/web/src/lib/"{canvasDocument,workspaceFileClient}.ts \
    "$server/media/"{service/DeclarativeMediaProviderEngine,controller/DeclarativeMediaProviderController}.java \
    "$server/service/asset/CanvasPlacementService.java" "$server/service/"{settings/SettingsService,skill/SkillRepository,workspacefile/CanvasTextBindings,workspacefile/WorkspaceFileKinds}.java; do
    echo v2 > "$file"
    [[ $(plan) =~ ^[0-9a-f]{64}:[0-9a-f]{64}$ ]]
    echo v1 > "$file"
done
[[ $(plan) == unchanged ]]
mv "$repo/apps/web/src/lib/canvasDocument.ts" "$repo/missing"
if plan >/dev/null; then exit 1; fi
bash deploy/migrationPlan.sh "$PWD/apps/server/src/main/resources/db/migration" "$tmp/hash" "$PWD" >/dev/null

bash tests/ci/generationPlan.sh

systemctl() { [[ $1 == is-enabled ]]; }
if snapshot_proxy "$tmp/empty"; then echo "enabled but stopped proxy ignored" >&2; exit 1; fi
systemctl() { return 1; }
snapshot_proxy "$tmp/empty"
[[ ! -e "$tmp/empty/public.conf" ]]
