#!/usr/bin/env bash
# Usage: deploy/db-password-check.sh < .env   (exit 0 when the Postgres password is fit for the public VM)
# The VM's database port is loopback-only, but anything on the VM (or a container that is ever compromised) could
# still log in with the compose default. Refuse an empty, default or short password before anything is deployed.
set -euo pipefail
# Read the value the way Docker Compose does: a Windows line ending is not part of it, an unquoted " # ..." is a
# comment, and a quoted value ends at its closing quote. Otherwise "pumpwatch   # change me" would pass as long.
pw=$({ tr -d '\r' | grep -E '^[[:space:]]*(export[[:space:]]+)?POSTGRES_PASSWORD[[:space:]]*=' || true; } | tail -n 1 \
  | sed -E 's/^[[:space:]]*(export[[:space:]]+)?POSTGRES_PASSWORD[[:space:]]*=[[:space:]]*//' \
  | sed -E '/^["'"'"']/!{s/[[:space:]]+#.*$//; s/[[:space:]]+$//;}; s/^"([^"]*)".*$/\1/; s/^'"'"'([^'"'"']*)'"'"'.*$/\1/')
if [ -z "$pw" ] || [ "$pw" = pumpwatch ] || [ "${#pw}" -lt 12 ]; then
  cat >&2 <<'MSG'
POSTGRES_PASSWORD in .env is empty, the default, or shorter than 12 characters. Set a strong one before deploying.
If the VM already has a database made with the old password, change it there too, or the apps cannot log in:
  ssh pumpwatch@<vm> "cd /opt/pumpwatch && docker compose exec -T postgres psql -U pumpwatch -d pumpwatch -c \"ALTER USER pumpwatch PASSWORD 'NEW'\""
To deploy once anyway, run with ALLOW_WEAK_DB_PASSWORD=1.
MSG
  exit 1
fi
