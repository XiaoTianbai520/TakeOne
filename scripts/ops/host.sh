set -euo pipefail
cd /opt/apps/takeone
sha=$(cat currentRelease)
echo "release=$sha"
build=$(find /data/jenkins/jobs/TakeOne/builds -mindepth 1 -maxdepth 1 -type d -printf '%f\n' | sort -n | tail -1)
if [[ "$build" =~ ^[0-9]+$ ]]; then
    xml="/data/jenkins/jobs/TakeOne/builds/$build/build.xml"
    result=$(sed -n 's/^  <result>\([A-Z]*\)<\/result>/\1/p' "$xml" | head -1)
    echo "jenkins=$build ${result:-pending}"
fi
for unit in nginx toonflow-public-nginx cpolar; do
    echo "$unit $(systemctl is-active "$unit")"
    systemctl is-active --quiet "$unit"
done
for name in postgres rustfs takeone-server jenkins; do
    state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$name")
    echo "$name $state"
    [[ "$state" == healthy || "$state" == running ]]
done
url=$(grep 'NewTunnel' /var/log/cpolar/access.log | grep takeone | tail -1 | grep -oE 'https://[a-zA-Z0-9.-]+' | tail -1)
echo "public=$url"
[[ "$1" != status ]] || exit 0
[[ "$sha" == "$(cat currentWebRelease)" && "$(readlink -f /var/www/takeone/current)" == "/var/www/takeone/releases/$sha" ]]
[[ "$(docker inspect -f '{{.Config.Image}}' takeone-server)" == "takeone-server:$sha" ]]
TOONFLOW_RELEASE="$sha" docker compose config --quiet
nginx -t
nginx -t -c /etc/nginx/toonflow-public.conf
docker exec postgres pg_isready -U root -d TakeOne
docker exec takeone-server bash -euo pipefail -c '
    cd /app/data/ffmpeg/linux-x64
    ./ffmpeg -loglevel error -f lavfi -i color=size=128x128 -frames:v 1 -c:v libx264 -f h264 - |
      ./ffprobe -v error -show_entries stream=codec_name -of csv=p=0 - | grep -x h264
    curl -fsS --max-time 10 http://192.168.1.111:8188/system_stats | grep -q devices
'
echo "ComfyUI OK"
for port in 3000 3100; do
    if curl -sS --max-time 3 -o /dev/null "http://192.168.1.102:$port/api/auth/bootstrap" 2>/dev/null; then exit 1; fi
done
df -h /data | tail -1
