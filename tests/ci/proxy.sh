#!/usr/bin/env bash
# Run with nginx on a Linux test host, isolated from installed sites and real storage.
set -euo pipefail
tmp=$(mktemp -d)
trap 'if [[ -s "$tmp/pid" ]]; then nginx -p "$tmp" -c "$tmp/proxy" -s quit; fi; rm -rf -- "$tmp"' EXIT
sed -e 's/listen 80;/listen 127.0.0.1:23081;/' \
    -e 's/127.0.0.1:3100/127.0.0.1:23082/' deploy/nginx/takeone.conf > "$tmp/inner"
cat > "$tmp/mock" <<'EOF'
server {
    listen 127.0.0.1:23081 default_server;
    server_name neighbor.test;
    return 418;
}
server {
    listen 127.0.0.1:23082;
    default_type application/json;
    location = /api/asset-library/uploads {
        return 200 '{"url":"http://192.168.1.102:9000/takeone-assets/staging/x"}';
    }
    location = /api/asset-library/assets/1/content {
        return 302 http://192.168.1.102:9000/takeone-assets/assets/x;
    }
    location / { return 200 "$host:$http_x_forwarded_proto"; }
}
EOF
sed -e '/^user /d' -e "s|/run/toonflow-public-nginx/nginx.pid|$tmp/pid|" \
    -e "s|/run/toonflow-public-nginx|$tmp|g;s|/var/log/apps|$tmp|g" \
    -e "s|http {|http { include $tmp/mock; include $tmp/inner;|" \
    -e 's/127.0.0.1:13002/127.0.0.1:23080/g;s/127.0.0.1:80;/127.0.0.1:23081;/g' \
    -e 's|proxy_pass http://192.168.1.102:9000;|proxy_pass http://127.0.0.1:23082;|' \
    deploy/nginx/public.conf > "$tmp/proxy"
nginx -p "$tmp" -c "$tmp/proxy"
base=http://127.0.0.1:23080
[[ $(curl -fsS -H 'Host: takeone.test' "$base/api/test") == takeone.test:https ]]
[[ $(curl -fsS "$base/api/asset-library/uploads") == '{"url":"/takeone-assets/staging/x"}' ]]
curl -sS -D - -o /dev/null "$base/api/asset-library/assets/1/content" | tr -d '\r' | grep -Fix 'Location: /takeone-assets/assets/x'
[[ $(curl -sS -o /dev/null -w '%{http_code}' "$base/takeone-assets/private") == 403 ]]
