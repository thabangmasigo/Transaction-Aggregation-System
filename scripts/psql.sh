#!/bin/sh
# Runs psql in the postgres container as the master user (transactions), with the password read from the container's
# own secret file (Postgres asks every connection for one). The services' schemas are on the search path, so their
# tables need no schema name. Arguments go to psql, e.g.:
#   scripts/psql.sh -c "select count(*) from transactions"
set -eu
cd "$(dirname "$0")/.."
exec docker compose exec -T -e PGOPTIONS="-c search_path=aggregation,file_ingestion,gateway,public" postgres sh -c \
	'PGPASSWORD="$(cat /run/secrets/postgres_password)" exec psql -U transactions -d transactions "$@"' psql "$@"
