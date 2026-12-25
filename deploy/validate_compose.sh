#!/usr/bin/env bash
set -euo pipefail

deploy_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

cp -R "$deploy_dir" "$tmp/deploy"
work="$tmp/deploy"

mkdir -p "$tmp/bg-state" "$work/db/certs"
touch "$tmp/bg-state/active.conf"
cp "$work/.env.example" "$work/.env"
cp "$work/db/.env.example" "$work/db/.env"
cp "$work/db/pg_hba.conf.example" "$work/db/pg_hba.conf"
cp "$work/dev/.env.example" "$work/dev/.env"

# 1. Validate production app Compose and ensure DB/Redis services are separated out.
docker compose --project-name bunch-validate-prod \
  --project-directory "$work" \
  --env-file "$work/.env" \
  -f "$work/compose.yaml" config --quiet

prod_services=$(docker compose --project-name bunch-validate-prod \
  --project-directory "$work" \
  --env-file "$work/.env" \
  -f "$work/compose.yaml" config --services)
if printf '%s\n' "$prod_services" | grep -Eq '^(postgres|redis)$'; then
  echo "deploy/compose.yaml must not define postgres or redis services." >&2
  exit 1
fi

# 2. Validate production blue-green + monitoring overlay merge.
APP_IMAGE="ghcr.io/team-bunch/bunch_server:latest" \
BLUE_GREEN_BASE="$work/compose.yaml" \
BLUE_GREEN_ASSETS="$work/blue-green" \
BLUE_GREEN_STATE="$tmp/bg-state" \
  docker compose --project-name bunch-validate-prod-bg \
    --project-directory "$work" \
    --env-file "$work/.env" \
    -f "$work/compose.yaml" \
    -f "$work/blue-green/compose.yaml" \
    -f "$work/blue-green/monitoring.compose.yaml" \
    config --quiet

# 3. Validate separated production DB Compose, mandatory DB_BIND_IP, and VPC-only port bindings.
docker compose --project-name bunch-validate-db \
  --project-directory "$work/db" \
  --env-file "$work/db/.env" \
  -f "$work/db/compose.yaml" config --quiet

if DB_BIND_IP="" docker compose --project-name bunch-validate-db \
  --project-directory "$work/db" \
  --env-file "$work/db/.env" \
  -f "$work/db/compose.yaml" config --quiet >/dev/null 2>&1; then
  echo "deploy/db/compose.yaml must fail when DB_BIND_IP is empty." >&2
  exit 1
fi

db_config=$(docker compose --project-name bunch-validate-db \
  --project-directory "$work/db" \
  --env-file "$work/db/.env" \
  -f "$work/db/compose.yaml" config --format json)
python3 - "$db_config" <<'PY'
import json
import sys

model = json.loads(sys.argv[1])
services = model["services"]
expected = {
    "postgres": ("10.0.0.20", 5432, "5432"),
    "redis": ("10.0.0.20", 6379, "6379"),
}
for name, (host_ip, target, published) in expected.items():
    ports = services[name].get("ports", [])
    assert len(ports) == 1, f"{name} expected 1 port mapping, got {ports}"
    mapping = ports[0]
    assert mapping.get("host_ip") == host_ip, f"{name} host_ip mismatch: {mapping}"
    assert mapping.get("target") == target, f"{name} target port mismatch: {mapping}"
    assert str(mapping.get("published")) == published, f"{name} published port mismatch: {mapping}"
PY

# 4. Validate N100 home dev Compose and blue-green overlay merge.
docker compose --project-name bunch-validate-dev \
  --project-directory "$work/dev" \
  --env-file "$work/dev/.env" \
  -f "$work/dev/compose.yaml" config --quiet

APP_IMAGE="ghcr.io/team-bunch/bunch_server:latest" \
BLUE_GREEN_BASE="$work/dev/compose.yaml" \
BLUE_GREEN_ASSETS="$work/blue-green" \
BLUE_GREEN_STATE="$tmp/bg-state" \
  docker compose --project-name bunch-validate-dev-bg \
    --project-directory "$work/dev" \
    --env-file "$work/dev/.env" \
    -f "$work/dev/compose.yaml" \
    -f "$work/blue-green/compose.yaml" \
    config --quiet

printf '%s\n' 'Deployment Compose template checks passed.'
