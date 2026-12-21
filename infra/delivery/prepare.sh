#!/usr/bin/env bash
# Use exactly the same file permissions for container tests and for real hosts.
set -euo pipefail
umask 077
base=${1:?installation directory}
install -d -m 700 "$base"/{infra/stack,infra/delivery,state,infra/stack/backups}
install -m 600 infra/stack/{compose.yml,configure.py} "$base/infra/stack/"
# PostgreSQL drops root before sourcing init.sh. These two scripts contain no secrets.
install -m 644 infra/stack/{init.sh,backup.sh} "$base/infra/stack/"
install -m 600 infra/delivery/{release.yml,smoke.sh} "$base/infra/delivery/"
if [[ ! -e "$base/infra/stack/.env" ]]; then
  python3 "$base/infra/stack/configure.py"
fi
test "$(stat -c %a "$base/infra/stack/.env")" = 600
CF_RELEASE=preflight docker compose --env-file "$base/infra/stack/.env" -p campusflow \
  -f "$base/infra/stack/compose.yml" -f "$base/infra/delivery/release.yml" config -q
