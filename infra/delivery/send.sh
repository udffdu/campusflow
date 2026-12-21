#!/usr/bin/env bash
set -euo pipefail
umask 077
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
printf '%s\n' "$CF_SSH_KEY" > "$temp/key"
unset CF_SSH_KEY
printf '%s %s\n' "$CF_HOST" "$CF_HOST_KEY" > "$temp/hosts"
remote() {
  ssh -T -i "$temp/key" -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes \
    -o UserKnownHostsFile="$temp/hosts" -o ConnectTimeout=20 -o ServerAliveInterval=20 \
    "cfdelivery@$CF_HOST" "$@"
}
if [[ $1 == rollback ]]; then
  remote rollback
else
  [[ $1 == deploy && $RELEASE =~ ^[0-9a-f]{40}-[0-9]+-[0-9]+$ && $DIGEST =~ ^[0-9a-f]{64}$ ]]
  printf '%s  images.tar.gz\n' "$DIGEST" | sha256sum -c -
  remote "deploy $RELEASE $DIGEST" <images.tar.gz
fi
remote status
