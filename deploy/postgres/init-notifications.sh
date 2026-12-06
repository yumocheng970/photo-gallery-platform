#!/bin/bash
# Postgres first-start hook (runs only when the data volume is empty): a separate database and role for
# notification-worker, which must never touch the gallery database.
set -euo pipefail
: "${NOTIFICATION_DB_PASSWORD:?set NOTIFICATION_DB_PASSWORD}"
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
     -v pw="$NOTIFICATION_DB_PASSWORD" <<'SQL'
CREATE ROLE notifications LOGIN PASSWORD :'pw';
CREATE DATABASE notifications OWNER notifications;
REVOKE CONNECT ON DATABASE gallery FROM PUBLIC;
SQL
echo "init-notifications: database 'notifications' and role ready"
