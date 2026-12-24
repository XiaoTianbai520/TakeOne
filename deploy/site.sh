# Only touch the dedicated site, including on rollback.
PUBLIC_CONF=/etc/nginx/toonflow-public.conf
PUBLIC_UNIT=/etc/systemd/system/toonflow-public-nginx.service

snapshot_site() {
    local dir=$1
    [[ ! -L "$NGINX_SITE" && ( ! -e "$NGINX_SITE" || -f "$NGINX_SITE" ) ]] || return 1
    [[ ! -e "$NGINX_LINK" || -L "$NGINX_LINK" ]] || return 1
    if [[ -f "$NGINX_SITE" ]]; then cp -a "$NGINX_SITE" "$dir/site" || return 1; fi
    if [[ -L "$NGINX_LINK" ]]; then cp -a "$NGINX_LINK" "$dir/link" || return 1; fi
    touch "$dir/site.snapshot"
}

enable_site() {
    install -m 0644 "$1" "$NGINX_SITE" && ln -sfnT "$NGINX_SITE" "$NGINX_LINK"
}

restore_site() {
    local dir=$1
    [[ -f "$dir/site.snapshot" && ( ! -e "$NGINX_LINK" || -L "$NGINX_LINK" ) ]] || return 1
    rm -f -- "$NGINX_LINK" "$NGINX_SITE" || return 1
    if [[ -f "$dir/site" ]]; then cp -a "$dir/site" "$NGINX_SITE" || return 1; fi
    if [[ -L "$dir/link" ]]; then cp -a "$dir/link" "$NGINX_LINK" || return 1; fi
}

snapshot_proxy() {
    local dir=$1
    if systemctl is-active --quiet toonflow-public-nginx; then
        cp "$PUBLIC_CONF" "$dir/public.conf"
        cp "$PUBLIC_UNIT" "$dir/toonflow-public-nginx.service"
    elif systemctl is-enabled --quiet toonflow-public-nginx; then
        echo "公网代理已启用但未运行，停止发布" >&2
        return 1
    fi
}

apply_proxy() {
    local src=$1 action=reload
    [[ -f "$src/public.conf" ]] || return 1
    if ! systemctl is-active --quiet toonflow-public-nginx; then action=restart; fi
    nginx -t -c "$src/public.conf" || return 1
    if ! cmp -s "$src/toonflow-public-nginx.service" "$PUBLIC_UNIT"; then
        install -m 0644 "$src/toonflow-public-nginx.service" "$PUBLIC_UNIT" || return 1
        systemctl daemon-reload || return 1
        action=restart
    fi
    install -m 0644 "$src/public.conf" "$PUBLIC_CONF" || return 1
    systemctl "$action" toonflow-public-nginx || return 1
    curl --retry 3 --retry-connrefused -fsS --max-time 10 http://127.0.0.1:13002/api/auth/bootstrap |
        grep -qE '"code"[[:space:]]*:[[:space:]]*200[,}]'
}
