#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ ! -f deployment/.env.a3 ]]; then
  (umask 077; python3 - <<'PY'
import secrets
from pathlib import Path
Path('deployment/.env.a3').write_text('A3_RABBIT_PASSWORD='+secrets.token_hex(24)+'\nA3_DB_PASSWORD='+secrets.token_hex(24)+'\n')
PY
  )
fi
if [[ ${A3_SKIP_BUILD:-false} != true ]]; then ./deployment/build.sh; fi
docker compose --env-file deployment/.env.a3 -f deployment/compose.a3.yaml up -d rabbitmq postgres
broker=$(docker compose --env-file deployment/.env.a3 -f deployment/compose.a3.yaml ps -q rabbitmq)
docker exec "$broker" rabbitmqctl await_startup
python3 deployment/apply-backpressure-policy.py --container "$broker" --vhost /
docker compose --env-file deployment/.env.a3 -f deployment/compose.a3.yaml up --build -d
printf 'A3 local ingest:18280/18282 consumer:18281 PostgreSQL:15433 RabbitMQ UI:18272\n'
