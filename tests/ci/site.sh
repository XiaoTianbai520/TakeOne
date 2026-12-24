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
