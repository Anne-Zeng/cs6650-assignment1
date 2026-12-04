#!/usr/bin/env bash
# Run full Java regressions against the already running local A3 PostgreSQL.
set -euo pipefail
cd "$(dirname "$0")/.."
python3 - <<'PY'
from pathlib import Path
import os,subprocess
values=dict(line.split('=',1) for line in Path('deployment/.env.a3').read_text().splitlines() if '=' in line and not line.startswith('#'))
env=os.environ.copy();env.update(A3_TEST_DB_URL='jdbc:postgresql://127.0.0.1:15433/skitrak',A3_TEST_DB_USER='skitrak',A3_TEST_DB_PASSWORD=values['A3_DB_PASSWORD'])
raise SystemExit(subprocess.run(['mvn','verify','-B','-ntp'],env=env).returncode)
PY
