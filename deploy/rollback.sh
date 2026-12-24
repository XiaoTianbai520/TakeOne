#!/usr/bin/env bash
# TakeOne 手动回滚：回退到最近一次成功部署之前的版本（只回退一层）。
# 前置：rollback/ 快照、上一版本镜像与前端目录仍存在。数据库不会自动回滚；
# 若这次发布执行了新的 Flyway 迁移，请先按部署手册用备份人工评估/恢复。
set -Eeuo pipefail
umask 022

APP_ROOT=${TAKEONE_APP_ROOT:-/opt/apps/takeone}
ROLLBACK_DIR="$APP_ROOT/rollback"
APP_ENV="$APP_ROOT/.env"
WEB_ROOT=${TAKEONE_WEB_ROOT:-/var/www/takeone}
APP_URL=${TAKEONE_APP_URL:-http://192.168.1.102}
NGINX_SITE=/etc/nginx/sites-available/takeone.conf
NGINX_LINK=/etc/nginx/sites-enabled/takeone.conf
source "$(dirname "$0")/site.sh"
IMAGE_REPO=takeone-server
BACKEND_URL=http://127.0.0.1:3100
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)-$$

log() { printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
die() { log "ERROR: $*" >&2; exit 1; }

exec 9>"$APP_ROOT/deploy.lock"
flock -n 9 || die "另一个部署/回滚正在进行"

[[ -f "$ROLLBACK_DIR/site.snapshot" ]] || die "缺少站点快照"
[[ -d "$ROLLBACK_DIR" && -f "$ROLLBACK_DIR/meta" ]] || die "没有可用的回滚快照：$ROLLBACK_DIR"
meta_get() {
    local key=$1
    sed -n "s/^${key}=//p" "$ROLLBACK_DIR/meta" | tail -n 1
}
PREV_RELEASE=$(meta_get PREV_RELEASE)
PREV_WEB=$(meta_get PREV_WEB)
PREV_BACKEND_URL=$(meta_get PREV_BACKEND_URL)
[[ -n "$PREV_RELEASE" ]] || die "快照里没有上一版本后端，无法回滚"
[[ -f "$ROLLBACK_DIR/compose.yaml" ]] || die "快照缺少上一版本 compose.yaml"
docker image inspect "$IMAGE_REPO:$PREV_RELEASE" >/dev/null 2>&1 || die "上一版本镜像不存在：$IMAGE_REPO:$PREV_RELEASE"
[[ "$PREV_BACKEND_URL" == "$BACKEND_URL" ]] || die "快照后端地址与当前部署不符"

# shellcheck disable=SC1090
set -a; source "$APP_ENV"; set +a

compose_prev() {
    TOONFLOW_RELEASE="$PREV_RELEASE" docker compose \
        --project-directory "$APP_ROOT" \
        --env-file "$APP_ENV" \
        -f "$ROLLBACK_DIR/compose.yaml" "$@"
}

log "手动回滚到 $PREV_RELEASE（前端 ${PREV_WEB:-<无>}）"
if [[ -n "$PREV_WEB" && -d "$WEB_ROOT/releases/$PREV_WEB" ]]; then
    ln -sfn "releases/$PREV_WEB" "$WEB_ROOT/current.next.$$"
    mv -Tf -- "$WEB_ROOT/current.next.$$" "$WEB_ROOT/current"
else
    rm -f -- "$WEB_ROOT/current"
fi

install -m 0644 "$ROLLBACK_DIR/compose.yaml" "$APP_ROOT/compose.yaml"
compose_prev up -d --no-build --pull never --remove-orphans --wait --wait-timeout 180

body=$(curl -fsS --max-time 10 "$PREV_BACKEND_URL/api/auth/bootstrap") || die "回滚后端 bootstrap 不可达"
grep -qE '"code"[[:space:]]*:[[:space:]]*200[[:space:]]*[,}]' <<<"$body" || die "回滚后端 bootstrap 响应异常"
code=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$PREV_BACKEND_URL/api/settings/get")
[[ "$code" == "401" ]] || die "回滚后端 401 门禁异常：$code"

restore_site "$ROLLBACK_DIR"
nginx -t
systemctl reload nginx
if [[ -f "$ROLLBACK_DIR/public.conf" ]]; then apply_proxy "$ROLLBACK_DIR"; fi
test "$(curl -sS --max-time 15 -o /dev/null -w '%{http_code}' "$APP_URL/")" = 200 || die "首页异常"
test "$(curl -sS --max-time 15 -o /dev/null -w '%{http_code}' "$APP_URL/api/settings/get")" = 401 || die "401 门禁异常"

printf '%s\n' "$PREV_RELEASE" > "$APP_ROOT/currentRelease.tmp"
mv -f -- "$APP_ROOT/currentRelease.tmp" "$APP_ROOT/currentRelease"
if [[ -n "$PREV_WEB" ]]; then
    printf '%s\n' "$PREV_WEB" > "$APP_ROOT/currentWebRelease.tmp"
else
    : > "$APP_ROOT/currentWebRelease.tmp"
fi
mv -f -- "$APP_ROOT/currentWebRelease.tmp" "$APP_ROOT/currentWebRelease"
if [[ -f "$ROLLBACK_DIR/currentMigrationsHash" ]]; then
    cp -a "$ROLLBACK_DIR/currentMigrationsHash" "$APP_ROOT/currentMigrationsHash"
fi

compose_prev ps || true
mv -- "$ROLLBACK_DIR" "$APP_ROOT/rollback-consumed-$RUN_ID"
log "手动回滚完成：当前后端 $PREV_RELEASE；旧快照留档于 $APP_ROOT/rollback-consumed-$RUN_ID"
