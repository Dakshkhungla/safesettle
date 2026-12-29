#!/bin/sh
# Starts Postgres as the postgres user. initdb runs once, on an empty PGDATA.
# gosu execs, so the postmaster keeps this pid and supervisord can restart it after a SIGKILL.
set -e

PGBIN=$(ls -d /usr/lib/postgresql/*/bin | head -1)

mkdir -p "$PGDATA" /var/run/postgresql /var/log/postgresql
chown -R postgres:postgres "$PGDATA" /var/run/postgresql /var/log/postgresql
chmod 700 "$PGDATA"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  gosu postgres "$PGBIN/initdb" -D "$PGDATA" -U "$LEDGER_DB_USER" --auth=trust
fi

exec gosu postgres "$PGBIN/postgres" \
  -D "$PGDATA" \
  -c listen_addresses=127.0.0.1 \
  -c port=5432 \
  -c max_connections=20 \
  -c shared_buffers=48MB \
  -c fsync=on \
  -c full_page_writes=on
