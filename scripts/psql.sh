#!/bin/sh
# Runs psql in the postgres container as the transactions user, with the password read from the container's own
# secret file (Postgres asks every connection for one). Arguments go to psql, e.g.:
#   scripts/psql.sh -c "select count(*) from transactions"
set -eu
cd "$(dirname "$0")/.."
exec docker compose exec -T postgres sh -c \
	'PGPASSWORD="$(cat /run/secrets/postgres_password)" exec psql -U transactions -d transactions "$@"' psql "$@"
