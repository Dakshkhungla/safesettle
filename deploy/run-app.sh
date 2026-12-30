#!/bin/sh
# Waits for Postgres, creates the database once, then starts the service in the foreground.
set -e

PGBIN=$(ls -d /usr/lib/postgresql/*/bin | head -1)

for i in $(seq 1 60); do
  if gosu postgres "$PGBIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then break; fi
  sleep 1
done

gosu postgres "$PGBIN/psql" -h 127.0.0.1 -p 5432 -U "$LEDGER_DB_USER" -d postgres \
  -c "select 1 from pg_database where datname = 'ledger'" | grep -q 1 \
  || gosu postgres "$PGBIN/createdb" -h 127.0.0.1 -p 5432 -U "$LEDGER_DB_USER" ledger

exec java $JAVA_TOOL_OPTIONS -jar /app/app.jar --server.port="${PORT:-8080}"
