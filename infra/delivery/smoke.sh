#!/usr/bin/env bash
set -euo pipefail
base=http://127.0.0.1:8088
get() { curl --noproxy '*' -fsS --max-time 6 "$base$1"; }
check() {
  get / | grep -q 'id="app"' &&
  [[ $(get /release.txt) == "$1" ]] &&
  get /api/v1/health | jq -e '.status=="UP" and .service=="platform"' >/dev/null &&
  get /api/v1/room-applications/health | jq -e '.status=="UP"' >/dev/null &&
  get /api/v1/maintenance/csrf | jq -e '.headerName=="X-M3-XSRF-TOKEN" and (.token|length)>0' >/dev/null &&
  [[ $(curl --noproxy '*' -sS --max-time 6 -o /dev/null -w '%{http_code}' "$base/api/m1/v1/rooms") == 401 ]]
}
for ((i=0; i<60; i++)); do
  if check "$1" 2>/dev/null; then
    echo "PASS $1 web, gateway, platform, seats auth, rooms, maintenance"
    exit 0
  fi
  sleep 3
done
echo "Readiness failed for $1" >&2
exit 1
