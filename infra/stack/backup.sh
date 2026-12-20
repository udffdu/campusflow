#!/bin/sh
set -eu
umask 077
root=${BACKUP_DIR:-/backups}
mkdir -p "$root"
snapshot() (
  set -eu
  stamp=$(date -u '+%Y%m%dT%H%M%SZ')
  temp=$(mktemp -d "$root/.partial.XXXXXX")
  for module in platform seats rooms maintenance; do
    key="$(printf '%s' "$module" | tr '[:lower:]' '[:upper:]')_PASSWORD"
    PGPASSWORD=$(printenv "$key")
    export PGPASSWORD
    name="cf_$module"
    # Do not publish a snapshot before Flyway creates the schema.
    psql -X -w -U "$name" -d "$name" -Atc "select count(*) from pg_tables where tablename='flyway_schema_history'" | grep -qx '1'
    pg_dump -w -U "$name" -Fc -f "$temp/$name.dump" "$name"
    pg_restore -l "$temp/$name.dump" >/dev/null
    unset PGPASSWORD
  done
  (cd "$temp" && sha256sum ./*.dump > SHA256SUMS)
  test ! -e "$root/$stamp"
  mv "$temp" "$root/$stamp"
  printf 'Snapshot ready %s\n' "$stamp"
)
if [ "${1:-}" = once ]; then snapshot; exit 0; fi
while true; do
  if /bin/sh "$0" once; then
    sleep 86400
  else
    echo 'Snapshot failed. Check database readiness and disk space. Retrying in five minutes.' >&2
    sleep 300
  fi
done
