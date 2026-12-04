# Actual local Assignment 3 regression evidence

This is local implementation validation, not AWS performance evidence. No EC2/ALB
resources were provisioned or changed. A2 containers/data were not replaced.
The isolated project is `skitrak-a3`, on loopback182xx / PostgreSQL15433 ports.

See the [full-scale performance evidence](performance/README.md) for the subsequent 500K, 1M and endurance experiments, and the clean 136-test build. The smaller runs below document the earlier regression stage.

## Initial Java regressions

`unit-tests.json` and `build.log`:129tests,0failures/errors/skips:
common6,server24,A2consumer25,client33,A3consumer41. The A3 total includes five actual
PostgreSQL tests with private per-test schemas, not mocked SQL or skipped DB tests.
They check raw/summary transactional rollback, replay after a remote commit, conflicting
identity, exact half-open distinct-user windows, real constraint isolation and DB metrics.
Other tests cover journal atomicity/capacity/restart, retry, half-open admission and
old in-flight completions, bounded query admission, pacing and DB-aware client drain.

## Real HTTP, WebSocket and fault recovery

`final-integration.json` plus `pipeline.json` record:

- Cross-node real WebSocket totals/order/ties and duplicate requests.
- Actual PostgreSQL stop: Stats returns503, pending journal survives consumer restart.
- Same-ID replay after recovery does not double count; independently calculated own
  stats/favorite lift match. Ingest still routes reads to the private persistence API.
- A fixture-only PostgreSQL trigger forces a data error. Its raw persistent copy reaches
  `resort.1.dead` with publisher-confirmed quarantine metadata, and healthy neighbors
  continue to persist. Fixture triggers are removed; dead letters are retained as evidence.

`query-isolation.json` records a separate lock-contention regression: two blocked
persisted reads occupy only their allotted query slots, excess reads get429, and
health/hot-snapshot responses remain available. This small test is not a latency SLA claim.

`restore.json` verifies pg_dump restored into an independently named new DB, with
raw/summary count and vertical reconciliation. Only that verification DB is removed;
the source DB, journals and volumes are preserved. Dumps are private in `/private/tmp/a3-backups`.

## Load-tool regressions

`load-regressions.json` points to actual raw logs/CSVs/analytics JSON under
`load-tests/results`. Each run checks exact accepted/persisted count deltas and final
HTTP/WebSocket snapshots; monitoring completes with0errors.

- One10,000-event smoke:0final failures,198429retries, no retry-deadline failures.
  Observed local end-to-end1146.53events/s. This is a smoke observation, not sustained capacity.
- Five10,000-event batch/flush cases (100/100,500/100,1000/100,1000/500,5000/1000):
  all pass,0final failures. These verify experiment execution/configuration/restore,
  not the best configuration for500K/1M workloads. Persistent DB size grows between runs.
- One10-second pacing regression: target80attempts/s,800events,0final failures.
  The input100 used by that tool check is a control value, not a claimed measured maximum.
  This does not satisfy the assignment's documented endurance-duration experiment.

Histograms are fixed-memory bucket upper bounds. PostgreSQL/API/host counters are
raw evidence, not inferred SLA success. Monitor samples may miss short queue spikes;
Docker shares local host resources with other applications. Cold starts, deliberate
outages and cumulative histograms must not be mixed into steady-load comparisons.

The [requirements map](../../REQUIREMENTS_A3.md) connects the handout to the code and evidence.
