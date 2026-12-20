#!/bin/sh
# Run once in the official image, without exposing passwords in command arguments.
(
  set -eu
  for module in platform seats rooms maintenance; do
    key="$(printf '%s' "$module" | tr '[:lower:]' '[:upper:]')_PASSWORD"
    psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres -v role="cf_$module" -v key="$key" <<'SQL'
\getenv secret :key
CREATE ROLE :"role" LOGIN PASSWORD :'secret';
CREATE DATABASE :"role" OWNER :"role";
REVOKE ALL ON DATABASE :"role" FROM PUBLIC;
SQL
  done
)
