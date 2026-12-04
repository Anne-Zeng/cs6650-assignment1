# Assignment 3 local load tests

All commands below target the isolated local A3 stack; none deploys or mutates AWS.
Start it using `./deployment/local-a3-up.sh`. Build with Java11/Maven before testing.

## Correctness and faults

```bash
python3 monitoring/verify_a3_local.py --day 270
python3 monitoring/verify_a3_query_isolation.py
```

Choose two unused adjacent days on subsequent runs. The verifier checks both nodes'
WebSockets and duplicates, stops PostgreSQL, checks stats503, restarts the consumer
while DB is down, replays identities and checks exact recovery. A fixture-only SQL
trigger forces a permanent DB failure: its persistent/confirmed RabbitMQ quarantine
copy and healthy neighboring writes are verified. The trigger is removed in cleanup;
volumes are preserved. Do not run this concurrently with other producers or benchmarks.

## Progressive and batch runs

```bash
python3 load-tests/run.py --mode smoke --docker
python3 load-tests/batch_sweep.py --mode smoke
# The reported tuning sweep uses --mode tuning (50,000 per setting).
python3 load-tests/run.py --mode baseline --threads 128 --docker
python3 load-tests/run.py --mode stress --threads 512 --docker
python3 load-tests/run.py --mode endurance --max-throughput MEASURED_DB_EVENTS_PER_SEC --duration 1800 --docker
```

`--java` can supply the full Java11 binary path. Baseline=500K, stress=1M.
Use the same seed, resources, DB state policy and load settings across comparisons.
Persistent accumulated state is retained; UUIDs are fresh each run. Record that data
size/cache state can change results. `configs/batches.json` has the five exploratory
batch/interval settings, not a full-factorial12-configuration experiment. Per-resort
batch sizing means achieved batch size depends on traffic and the flush deadline.
The sweep restarts only its local consumer after drain and restores initial tuning
when safe. It never deletes data to make a run pass.

Endurance paces all POST attempts at80% of the measured sustained DB-completed rate.
Retries consume pacing slots, so measured successful rate may be lower. Event count
covers every scheduled attempt interval across the requested duration, including warmup. It is a count-controlled paced run; record
actual elapsed duration and rate and extend if necessary to meet the documented
endurance window. A short smoke is not a30-minute endurance result. Endurance generates the same seeded workload on demand. UUID generation is
inside sending time for this mode. Other modes retain pregeneration. Large runs
write compressed per-attempt CSVs. The default Java phase timeout extends by ten
minutes beyond the requested endurance window.

## Local two-node routing and tuning

On macOS, start a loopback-only Apache 2.4 proxy in a separate terminal.
Use a temporary runtime directory accessible to the system httpd.

```bash
run_dir=$(mktemp -d /private/tmp/skitrak-a3-proxy.XXXXXX)
cp load-tests/configs/httpd-local.conf "$run_dir/httpd.conf"
/usr/sbin/httpd -d "$run_dir" -f "$run_dir/httpd.conf" -DFOREGROUND
```

```bash
python3 load-tests/batch_sweep.py --mode tuning
python3 load-tests/run.py --mode stress --threads 512 --docker \
  --base-url http://127.0.0.1:18283 \
  --ingest-node http://127.0.0.1:18280 --ingest-node http://127.0.0.1:18282
```

The tuning profile sends 50,000 events per setting, including 3,200 warmup events.
Direct node counters record confirmed publishes on each upstream. The public
client independently checks exact unique DB growth and the final live snapshots.
`monitoring/summarize_a3.py` computes run-scoped distributions from drained
snapshots, and throughput quarters from the actual HTTP attempt time window.

## Evidence and interpretation

Every invocation creates a timestamped directory under `load-tests/results` with:

- `run.json`: mode, actual writer settings, client command, UTC boundaries, outcome.
- `client.log` plus request/push CSVs and final HTTP/WebSocket leaderboard snapshots.
- `results/analytics-results.json`: all persisted core/analytics query results,
  also printed by the Java client. `A3_MODE=true` enables this when running the jar
  directly; default A2 behavior remains available. Persisted raw-count delta must
  equal successful swipes after the entire pipeline drains.
- `monitor/samples.jsonl`, CSV and summary: journal/queue/pool/DB counters and optional
  Docker CPU/memory/network/block I/O; data collection errors are retained as errors.
- `postgres.log`: lock-wait and database logs for the run when `--docker` is enabled.

Latency histograms are bounded-memory bucket upper bounds. Transaction latency
includes DB pool acquisition/schema warmup on first use; journal-to-completion lag
also includes waiting and retries. Do not call either HTTP acceptance latency.
Use interval deltas for QPS/cache-hit ratios; monitor SQL contributes to DB QPS.
Current lock-wait duration is sampled from `pg_locks.waitstart`; short completed
waits may be missed. PostgreSQL logs waits exceeding200ms and their completion.
`pg_stat_statements` is enabled by the supplied Compose. Docker metrics describe
local containers, not EC2 host performance. No local result proves a cloud SLA.

Inspect memory, writer/pool waiting, oldest journal age, outbox, failed writes,
CPU and disk growth across the entire steady-load window. In a normal lossless
benchmark, new dead-letter counts must remain zero. A lower Ready count alone is
not success: pending writes may have moved into the local journal.

## Unit/integration tests

`mvn verify` runs ordinary tests. Seven real PostgreSQL tests are opt-in via
`A3_TEST_DB_URL`, `A3_TEST_DB_USER`, `A3_TEST_DB_PASSWORD`. Each owns and removes a
unique schema, never truncates existing data. A skipped database test is not a pass.
See `deployment/test-a3.sh` to populate these env vars privately from local credentials.
The default application build does not require a live database.

The [local performance index](../results/a3-local/performance/README.md) links the measurements, query probes, independent SQL checks and client screenshot. The [course report](../output/pdf/assignment3-local-performance.pdf) combines the design and measured results.
