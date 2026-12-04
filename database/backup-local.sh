#!/usr/bin/env bash
set -euo pipefail
umask 077
output=${1:-database/backups}
mkdir -p "$output"
archive="$output/skitrak-$(date -u +%Y%m%dT%H%M%SZ).dump"
docker exec skitrak-a3-postgres-1 pg_dump -U skitrak -d skitrak -Fc > "$archive.partial"
mv "$archive.partial" "$archive"
printf 'Consistent PostgreSQL backup: %s\n' "$archive"
