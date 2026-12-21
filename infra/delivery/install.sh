#!/usr/bin/env bash
# Run as root from a reviewed checkout. Never invoked by the deployment key.
set -euo pipefail
umask 077
[[ $EUID == 0 && $1 =~ ^ssh-ed25519\ [A-Za-z0-9+/=]+\ campusflow-(development|production)$ ]]
ssh-keygen -l -f /dev/stdin <<<"$1" >/dev/null
docker compose version
base=/opt/campusflow
install -d -m 700 "$base"/{infra/stack,infra/delivery,state,infra/stack/backups}
install -m 600 infra/stack/{compose.yml,init.sh,backup.sh,configure.py} "$base/infra/stack/"
install -m 600 infra/delivery/{release.yml,smoke.sh} "$base/infra/delivery/"
if [[ ! -e "$base/infra/stack/.env" ]]; then
  python3 "$base/infra/stack/configure.py"
fi
CF_RELEASE=preflight docker compose --env-file "$base/infra/stack/.env" -p campusflow \
  -f "$base/infra/stack/compose.yml" -f "$base/infra/delivery/release.yml" config -q
install -m 700 infra/delivery/release.sh /usr/local/sbin/campusflow
if ! id -u cfdelivery >/dev/null 2>&1; then
  useradd --system --home-dir /var/lib/cfdelivery --shell /bin/sh cfdelivery
fi
[[ $(getent passwd cfdelivery | cut -d: -f6) == /var/lib/cfdelivery ]]
install -d -o root -g root -m 755 /var/lib/cfdelivery{,/.ssh}
auth=/var/lib/cfdelivery/.ssh/authorized_keys
printf '%s %s\n' 'restrict,command="sudo -n /usr/local/sbin/campusflow \"$SSH_ORIGINAL_COMMAND\""' "$1" > "$auth"
chmod 644 "$auth"
printf '%s\n' 'cfdelivery ALL=(root) NOPASSWD: /usr/local/sbin/campusflow' > "$base/sudoers"
visudo -cf "$base/sudoers"
install -m 440 "$base/sudoers" /etc/sudoers.d/campusflow
echo 'CampusFlow release receiver installed'
