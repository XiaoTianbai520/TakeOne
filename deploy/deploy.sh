#!/usr/bin/env bash
# TakeOne 宿主部署脚本：纯后端容器 + 宿主 Nginx 托管前端静态资源。
# 用法：deploy.sh <40位commit SHA> [workspace路径]
# 首次从旧形态切入或 Flyway 迁移目录指纹变化时，必须显式设置
# TAKEONE_MIGRATIONS_CONFIRMED=true，脚本会先做数据库备份再切换。
set -Eeuo pipefail
umask 022

RELEASE=${1:-}
WORKSPACE=${2:-/opt/apps/takeone-ci/workspace}
APP_ROOT=${TAKEONE_APP_ROOT:-/opt/apps/toonflow/deployment}
APP_ENV="$APP_ROOT/.env"
WEB_ROOT=${TAKEONE_WEB_ROOT:-/var/www/takeone}
DATA_ROOT=${TAKEONE_DATA_ROOT:-/data/toonflow}
BACKUP_ROOT=${TAKEONE_BACKUP_ROOT:-/data/backup/postgres}
PG_CONTAINER=${TAKEONE_PG_CONTAINER:-postgres}
APP_URL=${TAKEONE_APP_URL:-http://192.168.1.102}
# 旧 ToonFlow 兼容栈占用回环 127.0.0.1:3000，TakeOne 后端固定改用 3100。
BACKEND_HOST=127.0.0.1
BACKEND_PORT=3100
BACKEND_URL="http://$BACKEND_HOST:$BACKEND_PORT"
LEGACY_BACKEND_URL="http://192.168.1.102:3000"
LAN_HOST=192.168.1.102
NGINX_SITE=/etc/nginx/sites-available/takeone.conf
NGINX_LINK=/etc/nginx/sites-enabled/takeone.conf
IMAGE_REPO=toonflow-server
KEEP_RELEASES=${TAKEONE_KEEP_RELEASES:-5}
ALLOW_MIGRATIONS=${TAKEONE_MIGRATIONS_CONFIRMED:-false}
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)-$$
export DOCKER_BUILDKIT=1
export BUILDKIT_PROGRESS=plain

log() { printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
die() { log "ERROR: $*" >&2; exit 1; }

SNAPSHOT_DIR=""
WEB_STAGE=""
MOVED_SITES_DIR=""
ROLLBACK_ARMED=0

compose_file() {
    local file=$1 release=$2
    shift 2
    TOONFLOW_RELEASE="$release" docker compose \
        --project-directory "$APP_ROOT" \
        --env-file "$APP_ENV" \
        -f "$file" "$@"
}

write_atomic() {
    local dest=$1 content=$2 mode=${3:-0600} tmp
    tmp="$dest.tmp.$$"
    printf '%s\n' "$content" > "$tmp"
    chmod "$mode" "$tmp"
    mv -f -- "$tmp" "$dest"
}

cleanup_local() {
    if [[ -n "$WEB_STAGE" && -d "$WEB_STAGE" ]]; then
        rm -rf -- "$WEB_STAGE"
    fi
    if [[ -n "$SNAPSHOT_DIR" && -d "$SNAPSHOT_DIR" && "$SNAPSHOT_DIR" == "$APP_ROOT"/.deploy-snapshot-* ]]; then
        rm -rf -- "$SNAPSHOT_DIR"
    fi
}

on_exit() {
    local rc=$?
    trap - EXIT
    trap - TERM INT HUP
    if [[ "$rc" -ne 0 && "$ROLLBACK_ARMED" == "1" ]]; then
        log "部署失败（exit $rc），开始自动回滚"
        if rollback_live; then
            log "自动回滚完成"
        else
            log "ERROR: 自动回滚未完全成功，请人工检查"
        fi
    fi
    cleanup_local
    exit "$rc"
}
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

smoke_public() {
    local base=${1:-$APP_URL}
    local index
    local body code
    local assets asset headers
    local gzip_ok=0
    index=$(mktemp)
    if ! curl -fsS --max-time 15 "$base/" -o "$index"; then
        rm -f "$index"
        log "ERROR: 首页不可达 $base/"
        return 1
    fi
    if ! grep -qi '<!doctype html' "$index"; then
        rm -f "$index"
        log "ERROR: 首页不是 HTML 文档"
        return 1
    fi
    body=$(curl -fsS --max-time 15 "$base/api/auth/bootstrap") || { rm -f "$index"; return 1; }
    if ! grep -qE '"code"[[:space:]]*:[[:space:]]*200[[:space:]]*[,}]' <<<"$body"; then
        rm -f "$index"
        log "ERROR: /api/auth/bootstrap 响应不符合预期"
        return 1
    fi
    for endpoint in /api/settings/get /api/skills/get; do
        code=$(curl -sS --max-time 15 -o /dev/null -w '%{http_code}' "$base$endpoint") || { rm -f "$index"; return 1; }
        if [[ "$code" != "401" ]]; then
            rm -f "$index"
            log "ERROR: $endpoint 未登录期望 401，实际 $code"
            return 1
        fi
    done
    assets=$(grep -oE '(src|href)="/assets/[^"]+"' "$index" | sed -E 's/^[^"]*"([^"]+)"$/\1/' | sort -u || true)
    if [[ -z "$assets" ]]; then
        rm -f "$index"
        log "ERROR: 首页未引用任何 /assets/ 资源"
        return 1
    fi
    while IFS= read -r asset; do
        [[ -n "$asset" ]] || continue
        headers=$(curl -fsS --max-time 20 -H 'Accept-Encoding: gzip' -D - -o /dev/null "$base$asset") || { rm -f "$index"; return 1; }
        if grep -qi '^content-encoding:[[:space:]]*gzip' <<<"$headers"; then
            gzip_ok=1
        fi
    done <<<"$assets"
    rm -f "$index"
    if [[ "$gzip_ok" != "1" ]]; then
        log "ERROR: 静态资源未返回 gzip 压缩"
        return 1
    fi
    log "HTTP 冒烟通过：首页 200、bootstrap 200、settings/skills 401、静态资源 200 且 gzip 生效 ($base)"
}

smoke_local_backend() {
    local base=${1:-$BACKEND_URL} body code
    body=$(curl -fsS --max-time 10 "$base/api/auth/bootstrap") || return 1
    grep -qE '"code"[[:space:]]*:[[:space:]]*200[[:space:]]*[,}]' <<<"$body" || return 1
    code=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$base/api/settings/get") || return 1
    [[ "$code" == "401" ]]
}

restore_site_links() {
    local before="$SNAPSHOT_DIR/enabledBefore"
    local link name
    [[ -f "$before" ]] || return 1
    shopt -s nullglob
    for link in /etc/nginx/sites-enabled/*; do
        name=$(basename "$link")
        if ! grep -Fxq -- "$name" "$before"; then
            if [[ -L "$link" ]]; then
                rm -f -- "$link"
            else
                mv -- "$link" "$SNAPSHOT_DIR/extra-$name"
            fi
        fi
    done
    while IFS= read -r name; do
        [[ -n "$name" ]] || continue
        if [[ ! -e "/etc/nginx/sites-enabled/$name" && ! -L "/etc/nginx/sites-enabled/$name" ]]; then
            if [[ -n "$MOVED_SITES_DIR" && ( -e "$MOVED_SITES_DIR/$name" || -L "$MOVED_SITES_DIR/$name" ) ]]; then
                mv -- "$MOVED_SITES_DIR/$name" "/etc/nginx/sites-enabled/$name"
            elif [[ -e "/etc/nginx/sites-available/$name" ]]; then
                ln -s "../sites-available/$name" "/etc/nginx/sites-enabled/$name"
            fi
        fi
    done < "$before"
    shopt -u nullglob
}

rollback_live() {
    set +e
    local rollback_ok=0
    log "开始回滚：恢复前端链接、上一版本后端及原 Nginx 状态"

    if [[ -n "$PREV_WEB" && -d "$WEB_ROOT/releases/$PREV_WEB" ]]; then
        if ln -sfn "releases/$PREV_WEB" "$WEB_ROOT/current.next.$$" && mv -Tf -- "$WEB_ROOT/current.next.$$" "$WEB_ROOT/current"; then
            log "前端已指回 $PREV_WEB"
        else
            log "ERROR: 前端链接回滚失败"
            rollback_ok=1
        fi
    else
        rm -f -- "$WEB_ROOT/current"
    fi

    if [[ -n "$PREV_RELEASE" && -f "$SNAPSHOT_DIR/compose.yaml" ]]; then
        install -m 0644 "$SNAPSHOT_DIR/compose.yaml" "$APP_ROOT/compose.yaml" || rollback_ok=1
        if compose_file "$SNAPSHOT_DIR/compose.yaml" "$PREV_RELEASE" \
            up -d --no-build --pull never --remove-orphans --wait --wait-timeout 180; then
            log "上一版本后端已恢复：$PREV_RELEASE"
        else
            log "ERROR: 上一版本后端恢复失败"
            rollback_ok=1
        fi
        if smoke_local_backend "$PREV_BACKEND_URL"; then
            log "回滚后端本地冒烟通过"
        else
            log "ERROR: 回滚后端本地冒烟失败"
            rollback_ok=1
        fi
    elif [[ -z "$PREV_RELEASE" ]]; then
        compose_file "$APP_ROOT/compose.yaml" "$RELEASE" stop || rollback_ok=1
        log "没有上一版本记录，已停止本次后端"
    else
        log "ERROR: 缺少上一版本 compose 快照，无法恢复后端"
        rollback_ok=1
    fi

    if [[ "$WAS_NGINX_ACTIVE" == "1" ]]; then
        if [[ -f "$SNAPSHOT_DIR/nginx-takeone.conf" ]]; then
            install -m 0644 "$SNAPSHOT_DIR/nginx-takeone.conf" "$NGINX_SITE" || rollback_ok=1
        else
            rm -f -- "$NGINX_SITE"
        fi
        restore_site_links || rollback_ok=1
        if nginx -t && systemctl reload-or-restart nginx; then
            log "Nginx 已恢复为回滚前配置"
        else
            log "ERROR: Nginx 回滚失败"
            rollback_ok=1
        fi
        if [[ -n "$PREV_RELEASE" ]]; then
            smoke_public "$APP_URL" || rollback_ok=1
        fi
    else
        rm -f -- "$NGINX_LINK"
        if [[ -f "$SNAPSHOT_DIR/nginx-takeone.conf" ]]; then
            install -m 0644 "$SNAPSHOT_DIR/nginx-takeone.conf" "$NGINX_SITE" || rollback_ok=1
        else
            rm -f -- "$NGINX_SITE"
        fi
        restore_site_links || rollback_ok=1
        systemctl stop nginx >/dev/null 2>&1 || true
        log "Nginx 已恢复为回滚前的停用状态"
        if [[ -n "$PREV_RELEASE" ]]; then
            local code
            code=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$PREV_BACKEND_URL/api/settings/get")
            [[ "$code" == "401" ]] || { log "ERROR: 回滚后 401 门禁异常：$code"; rollback_ok=1; }
        fi
    fi
    set -e
    return "$rollback_ok"
}

backup_database() {
    local backup tmp
    mkdir -p "$BACKUP_ROOT"
    chmod 700 "$BACKUP_ROOT"
    backup="$BACKUP_ROOT/takeone-toonflow-$RUN_ID.dump"
    tmp="$backup.tmp"
    log "检测到迁移变化，备份数据库到 $backup"
    if ! docker exec "$PG_CONTAINER" pg_dump -Fc -U root -d toonflow > "$tmp"; then
        rm -f -- "$tmp"
        die "pg_dump 失败，未改动线上服务"
    fi
    if [[ ! -s "$tmp" ]]; then
        rm -f -- "$tmp"
        die "数据库备份为空，未改动线上服务"
    fi
    if ! docker exec -i "$PG_CONTAINER" pg_restore --list < "$tmp" > /dev/null; then
        rm -f -- "$tmp"
        die "pg_restore --list 校验失败，未改动线上服务"
    fi
    chmod 600 "$tmp"
    mv -f -- "$tmp" "$backup"
    write_atomic "$APP_ROOT/lastMigrationBackup" "$backup"
    log "数据库备份校验通过：$(stat -c '%s' "$backup") 字节"
}

cleanup_old() {
    local current_web prev_web name kept=0
    current_web=$(basename "$(readlink -f "$WEB_ROOT/current")")
    prev_web=${PREV_WEB:-}
    while IFS= read -r name; do
        [[ -n "$name" && "$name" != .* ]] || continue
        if [[ "$name" == "$current_web" || "$name" == "$prev_web" || "$kept" -lt "$KEEP_RELEASES" ]]; then
            kept=$((kept + 1))
        else
            log "清理旧前端产物：$name"
            rm -rf -- "$WEB_ROOT/releases/$name"
        fi
    done < <(find "$WEB_ROOT/releases" -mindepth 1 -maxdepth 1 -type d -printf '%T@ %f\n' | sort -rn | awk '{print $2}')

    local tag count=0
    while IFS= read -r tag; do
        [[ "$tag" =~ ^[0-9a-f]{40}$ ]] || continue
        if [[ "$tag" == "$RELEASE" || "$tag" == "$PREV_RELEASE" || "$count" -lt "$KEEP_RELEASES" ]]; then
            count=$((count + 1))
        else
            log "清理旧后端镜像：$IMAGE_REPO:$tag"
            docker image rm "$IMAGE_REPO:$tag" >/dev/null 2>&1 || true
        fi
    done < <(docker image ls "$IMAGE_REPO" --format '{{.CreatedAt}}|{{.Tag}}' | sort -r | cut -d'|' -f2)
}

main() {
    [[ "$RELEASE" =~ ^[0-9a-f]{40}$ ]] || die "需要完整 40 位提交 SHA"
    [[ -d "$WORKSPACE/.git" ]] || die "工作区不存在：$WORKSPACE"
    [[ "$(git -c safe.directory="$WORKSPACE" -C "$WORKSPACE" rev-parse HEAD)" == "$RELEASE" ]] || die "工作区 HEAD 不是目标提交 $RELEASE"
    [[ -d "$APP_ROOT" ]] || die "部署目录不存在：$APP_ROOT"
    [[ -f "$APP_ENV" ]] || die "缺少环境文件：$APP_ENV"
    [[ -d "$DATA_ROOT" ]] || die "数据目录不存在：$DATA_ROOT"
    for tool in docker curl nginx flock systemctl git install; do
        command -v "$tool" >/dev/null 2>&1 || die "缺少宿主工具：$tool"
    done

    mkdir -p "$APP_ROOT/nginx"
    exec 9>"$APP_ROOT/deploy.lock"
    flock -n 9 || die "另一个部署正在进行"

    # shellcheck disable=SC1090
    set -a; source "$APP_ENV"; set +a
    local name
    for name in TOONFLOW_DB_USERNAME TOONFLOW_DB_PASSWORD TOONFLOW_INTERNAL_TOKEN; do
        [[ -n "${!name:-}" ]] || die ".env 缺少 $name"
    done

    local dockerfile="$WORKSPACE/apps/server/Dockerfile"
    local web_dist="$WORKSPACE/build/web"
    local migrations="$WORKSPACE/apps/server/src/main/resources/db/migration"
    [[ -f "$WORKSPACE/deploy/compose.yaml" ]] || die "缺少 deploy/compose.yaml"
    [[ -f "$WORKSPACE/deploy/nginx/takeone.conf" ]] || die "缺少 deploy/nginx/takeone.conf"
    [[ -f "$dockerfile" ]] || die "缺少后端 Dockerfile"
    [[ -f "$web_dist/index.html" && -d "$web_dist/assets" ]] || die "缺少已构建前端产物 $web_dist，请先在 CI 容器执行 bun run verify:all"
    [[ -d "$migrations" ]] || die "缺少 Flyway 迁移目录"

    PREV_RELEASE=""
    if [[ -s "$APP_ROOT/currentRelease" ]]; then
        PREV_RELEASE=$(tr -d '[:space:]' < "$APP_ROOT/currentRelease")
    fi
    PREV_WEB=""
    if [[ -s "$APP_ROOT/currentWebRelease" ]]; then
        PREV_WEB=$(tr -d '[:space:]' < "$APP_ROOT/currentWebRelease")
    elif [[ -L "$WEB_ROOT/current" ]]; then
        PREV_WEB=$(basename "$(readlink -f "$WEB_ROOT/current")")
    fi
    # 旧部署形态（bridge + 3000 映射）从局域网地址访问；新形态（host + 回环 3100）从本机回环访问。
    PREV_BACKEND_URL=$LEGACY_BACKEND_URL
    if [[ -f "$APP_ROOT/compose.yaml" ]] && grep -qE '^[[:space:]]*network_mode:[[:space:]]*host' "$APP_ROOT/compose.yaml"; then
        PREV_BACKEND_URL=$BACKEND_URL
    fi
    log "目标版本 $RELEASE；上一后端 ${PREV_RELEASE:-<无>}；上一前端 ${PREV_WEB:-<无>}"

    local new_hash old_hash
    new_hash=$(cd "$migrations" && find . -maxdepth 1 -type f -name '*.sql' -printf '%f\n' | LC_ALL=C sort | while IFS= read -r f; do sha256sum "$f"; done | sha256sum | awk '{print $1}')
    old_hash=""
    if [[ -s "$APP_ROOT/currentMigrationsHash" ]]; then
        old_hash=$(tr -d '[:space:]' < "$APP_ROOT/currentMigrationsHash")
    fi
    local migration_changed=0
    if [[ "$new_hash" != "$old_hash" ]]; then
        migration_changed=1
        log "Flyway 迁移目录指纹：${old_hash:-<无记录>} -> $new_hash"
        if [[ "$ALLOW_MIGRATIONS" != "true" ]]; then
            log "检测到迁移变化（或首次执行尚无指纹基线），需要人工确认。未改动线上服务。"
            log "确认数据库备份与迁移方案后，以 TAKEONE_MIGRATIONS_CONFIRMED=true 重新执行部署。"
            exit 3
        fi
    fi

    log "构建纯后端镜像 $IMAGE_REPO:$RELEASE"
    docker build --network host --platform linux/amd64 \
        --build-arg BUN_TARBALL_REGISTRY=https://registry.npmjs.org \
        --label "org.opencontainers.image.revision=$RELEASE" \
        --tag "$IMAGE_REPO:$RELEASE" \
        --target backend \
        --file "$dockerfile" "$WORKSPACE"
    docker image inspect "$IMAGE_REPO:$RELEASE" >/dev/null

    mkdir -p "$WEB_ROOT/releases"
    chmod 0755 "$WEB_ROOT" "$WEB_ROOT/releases"
    if [[ ! -f "$WEB_ROOT/releases/$RELEASE/index.html" ]]; then
        WEB_STAGE="$WEB_ROOT/releases/.staging-$RELEASE-$$"
        rm -rf -- "$WEB_STAGE"
        mkdir -p "$WEB_STAGE"
        cp -a "$web_dist/." "$WEB_STAGE/"
        chown -R root:root "$WEB_STAGE"
        find "$WEB_STAGE" -type d -exec chmod 0755 {} +
        find "$WEB_STAGE" -type f -exec chmod 0644 {} +
        mv -- "$WEB_STAGE" "$WEB_ROOT/releases/$RELEASE"
        WEB_STAGE=""
    fi
    [[ -f "$WEB_ROOT/releases/$RELEASE/index.html" ]] || die "前端产物发布失败"

    if [[ "$migration_changed" == "1" ]]; then
        backup_database
    fi

    WAS_NGINX_ACTIVE=0
    if systemctl is-active --quiet nginx; then
        WAS_NGINX_ACTIVE=1
    fi
    SNAPSHOT_DIR="$APP_ROOT/.deploy-snapshot-$$"
    rm -rf -- "$SNAPSHOT_DIR"
    mkdir -m 700 -p "$SNAPSHOT_DIR"
    [[ -f "$APP_ROOT/compose.yaml" ]] && cp -a "$APP_ROOT/compose.yaml" "$SNAPSHOT_DIR/compose.yaml"
    [[ -f "$NGINX_SITE" ]] && cp -a "$NGINX_SITE" "$SNAPSHOT_DIR/nginx-takeone.conf"
    [[ -f "$APP_ROOT/nginx/takeone.conf" ]] && cp -a "$APP_ROOT/nginx/takeone.conf" "$SNAPSHOT_DIR/app-nginx-takeone.conf"
    for marker in currentRelease currentWebRelease currentMigrationsHash; do
        [[ -f "$APP_ROOT/$marker" ]] && cp -a "$APP_ROOT/$marker" "$SNAPSHOT_DIR/$marker"
    done
    if [[ -d /etc/nginx/sites-enabled ]]; then
        find /etc/nginx/sites-enabled -mindepth 1 -maxdepth 1 -printf '%f\n' | LC_ALL=C sort > "$SNAPSHOT_DIR/enabledBefore"
    else
        : > "$SNAPSHOT_DIR/enabledBefore"
    fi

    log "写入新 compose 与 Nginx 站点配置"
    ROLLBACK_ARMED=1
    compose_file "$WORKSPACE/deploy/compose.yaml" "$RELEASE" config --quiet
    install -m 0644 "$WORKSPACE/deploy/compose.yaml" "$APP_ROOT/compose.yaml"
    install -m 0644 "$WORKSPACE/deploy/nginx/takeone.conf" "$APP_ROOT/nginx/takeone.conf"
    install -m 0644 "$WORKSPACE/deploy/nginx/takeone.conf" "$NGINX_SITE"

    MOVED_SITES_DIR="$APP_ROOT/nginx-disabled-backup/$RUN_ID"
    mkdir -p "$MOVED_SITES_DIR"
    shopt -s nullglob
    local link
    for link in /etc/nginx/sites-enabled/*; do
        [[ "$(basename "$link")" == "takeone.conf" ]] && continue
        log "停用旧 Nginx 站点（留档）：$(basename "$link")"
        mv -- "$link" "$MOVED_SITES_DIR/$(basename "$link")"
    done
    shopt -u nullglob
    ln -sfn ../sites-available/takeone.conf "$NGINX_LINK"

    cat > "$SNAPSHOT_DIR/meta" <<EOF
PREV_RELEASE=$PREV_RELEASE
PREV_WEB=$PREV_WEB
WAS_NGINX_ACTIVE=$WAS_NGINX_ACTIVE
MOVED_SITES_DIR=$MOVED_SITES_DIR
APP_ROOT=$APP_ROOT
WEB_ROOT=$WEB_ROOT
APP_ENV=$APP_ENV
APP_URL=$APP_URL
PREV_BACKEND_URL=$PREV_BACKEND_URL
EOF

    log "启动后端容器（会替换旧 toonflow-live 编排并移除旧 agentRuntime）"
    compose_file "$APP_ROOT/compose.yaml" "$RELEASE" \
        up -d --no-build --pull never --remove-orphans --wait --wait-timeout 180
    smoke_local_backend || die "新后端本地冒烟失败"

    log "原子切换前端 current -> releases/$RELEASE"
    ln -sfn "releases/$RELEASE" "$WEB_ROOT/current.next.$$"
    mv -Tf -- "$WEB_ROOT/current.next.$$" "$WEB_ROOT/current"

    log "校验并启用 Nginx"
    nginx -t
    systemctl enable nginx >/dev/null 2>&1 || true
    systemctl reload-or-restart nginx
    systemctl is-active --quiet nginx || die "Nginx 未处于运行状态"
    smoke_public "$APP_URL" || die "经 Nginx 的公网入口冒烟失败"

    local check_port
    for check_port in 3000 "$BACKEND_PORT"; do
        if curl -sS --max-time 3 -o /dev/null "http://$LAN_HOST:$check_port/api/auth/bootstrap" 2>/dev/null; then
            die "后端 $check_port 端口仍可从局域网地址访问，应仅监听 127.0.0.1"
        fi
    done
    log "后端端口（3000 旧入口已关闭、$BACKEND_PORT 仅回环）校验通过"

    install -m 0755 "$WORKSPACE/deploy/deploy.sh" "$APP_ROOT/deploy.sh.new"
    mv -f -- "$APP_ROOT/deploy.sh.new" "$APP_ROOT/deploy.sh"
    install -m 0755 "$WORKSPACE/deploy/rollback.sh" "$APP_ROOT/rollback.sh.new"
    mv -f -- "$APP_ROOT/rollback.sh.new" "$APP_ROOT/rollback.sh"

    write_atomic "$APP_ROOT/currentRelease" "$RELEASE"
    write_atomic "$APP_ROOT/currentWebRelease" "$RELEASE"
    write_atomic "$APP_ROOT/currentMigrationsHash" "$new_hash"

    rm -rf -- "$APP_ROOT/rollback"
    mv -- "$SNAPSHOT_DIR" "$APP_ROOT/rollback"
    SNAPSHOT_DIR=""
    ROLLBACK_ARMED=0

    log "部署成功：$RELEASE；入口 $APP_URL"
    compose_file "$APP_ROOT/compose.yaml" "$RELEASE" ps || true
    cleanup_old || log "WARN: 清理旧版本未完全成功（不影响本次发布）"
    log "回滚备份与上一版本元数据保存在 $APP_ROOT/rollback"
}

main "$@"
