#!/usr/bin/env bash
# The SSH forced command passes one string. Never evaluate it or unpack files on the host.
set -euo pipefail
umask 077
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
cd /opt/campusflow
[[ $# == 1 ]]
exec 9>state/lock
flock -w 30 9 || { echo 'Another release is active' >&2; exit 1; }
format='[0-9a-f]{40}-[0-9]+-[0-9]+'
current= previous=
if [[ -f state/live ]]; then
  read -r current previous < state/live
  [[ $current =~ ^$format$ && ( -z $previous || $previous =~ ^$format$ ) ]]
fi
compose() {
  docker compose --env-file infra/stack/.env -p campusflow -f infra/stack/compose.yml -f infra/delivery/release.yml "$@"
}
log() {
  printf '%s %s\n' "$(date -u +%FT%TZ)" "$*" | tee -a state/history
}
images() {
  local svc
  for svc in platform seats rooms maintenance gateway web; do
    docker image inspect --format '{{.Id}}' "campusflow/$svc:$1" || return 1
  done
}
apply() {
  export CF_RELEASE="$1"
  images "$1" | cmp -s - "state/$1.ids" || return 1
  compose up -d --pull never --no-build || return 1
  bash infra/delivery/smoke.sh "$1" || return 1
}
if [[ $1 == status ]]; then
  printf 'current=%s previous=%s\n' "$current" "$previous"
  [[ -n $current ]] || exit 0
  export CF_RELEASE=$current
  compose ps
  bash infra/delivery/smoke.sh "$current"
  exit
elif [[ $1 == rollback ]]; then
  [[ -n $previous ]] || { echo 'No previous healthy release' >&2; exit 1; }
  next=$previous
  log "rollback $current -> $next"
elif [[ $1 =~ ^retry-first\ ($format)\ ([0-9a-f]{64})$ ]]; then
  next=${BASH_REMATCH[1]}
  digest=${BASH_REMATCH[2]}
  # Host operator only. Never promote a different or previously rejected archive.
  [[ -z ${SUDO_USER:-} && -z $current && $(cat "state/$next.sha256") == "$digest" ]]
  [[ $(tail -1 state/history) == *" FAILED $next" ]]
  log "retry-first $next sha256=$digest"
elif [[ $1 =~ ^deploy\ ($format)\ ([0-9a-f]{64})$ ]]; then
  next=${BASH_REMATCH[1]}
  digest=${BASH_REMATCH[2]}
  tmp=$(mktemp state/incoming.XXXXXX)
  trap 'rm -f "$tmp"' EXIT
  [[ $(df -Pk . | awk 'END {print $4}') -gt 4194304 ]] || { echo 'Less than 4 GiB free'; exit 1; }
  timeout 1200 head -c 1073741824 > "$tmp"
  printf '%s  %s\n' "$digest" "$tmp" | sha256sum -c -
  if [[ -f state/$next.sha256 ]]; then
    [[ $(cat "state/$next.sha256") == "$digest" ]] || exit 1
  else
    docker load -i "$tmp"
    images "$next" > "state/$next.ids"
    echo "$digest" > "state/$next.sha256"
  fi
  log "received $next sha256=$digest"
  if [[ $current == "$next" ]]; then
    bash infra/delivery/smoke.sh "$current"
    exit
  fi
else
  echo 'Unsupported release command' >&2
  exit 2
fi
if [[ -n $current ]]; then
  export CF_RELEASE=$current
  compose exec -T backup sh /backup.sh once
fi
log "switch ${current:-empty} -> $next"
if apply "$next"; then
  printf '%s %s\n' "$next" "$current" > state/live.new
  mv state/live.new state/live
  log "healthy $next"
  exit 0
fi
log "FAILED $next"
if [[ -n $current ]]; then
  if apply "$current"; then
    log "recovered $current"
  else
    log "recovery failed for $current, operator intervention required"
  fi
fi
exit 1
