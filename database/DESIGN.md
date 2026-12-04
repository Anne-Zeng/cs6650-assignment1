# A3 database design

## Choice and schema

PostgreSQL17 suits the workload's exact distinct counts, time ranges, joins and
transactional multi-table increments. SQLite remains a durable local write-behind
journal, rather than the historical query database. This costs an additional local
commit, but lets accepted work survive a process restart while PostgreSQL is down.
No Redis or managed database is necessary for the initial budget-limited deployment.

`swipe_events` stores UUID identity, semantic fingerprint, season, resort/day/skier,
lift, vertical, synthetic run minute, ingest reception timestamp and a persistence
record timestamp. UUID uniqueness prevents duplicate raw records. The configured
season is carried to SQL; the local store is isolated by season. The A2 wire format
has no season field, so simultaneous multi-season ingestion requires extending that
contract before enabling multiple seasons on one broker topology.

`skier_day_stats` has primary key(season,resort,day,skier), runs, vertical and last
activity. `skier_lift_stats` adds liftID to that key and counts runs.
`skier_resort_activity` has key(skier,resort) and latest activity across seasons.
`resort_minute_stats` has key(UTC minute,resort), swipes and vertical. The raw table
is retained for exact arbitrary-window analytics; favorite-lift ties choose smaller
liftID. Exact active users use a half-open timestamp window. Each UTC minute/resort stores
1,024-bit membership sets keyed by skier-ID block in `skier_minute_masks`. A
statement-level insert trigger updates only newly admitted raw rows. Complete
covered minutes use the stored sets. The two partial edges and any unbackfilled
history use raw rows. Bitwise OR before counting deduplicates across resorts,
minutes and recurring weekday/hour groups. `mask_coverage` records the first
fully summarized minute. The independent raw-count regression covers both mixed
coverage and duplicate replay.

## Indexes and transactions

A time/skier composite raw index supports time-window filtering and distinct counts;
a persistence-time index supports inexpensive response freshness metadata. Day stats
have skier/season/resort/day for selective own-stats reads and
season/resort/day/vertical DESC/skier for Top100 without a full sort. Lift stats have
a skier-leading index. Visited resorts use their skier-leading primary key. Window distinct counts and participation read covered minute memberships and raw edges.
The per-second series groups raw events. Bounded series explicitly report truncation.

Every extra index increases WAL and write work. Use EXPLAIN(ANALYZE,BUFFERS) on a
representative populated database; selectivity differs for skier lookups versus
large time windows. No unmeasured latency target is claimed. Each batched writer
stages prepared inserts, inserts raw UUIDs ON CONFLICT DO NOTHING RETURNING their
IDs, checks fingerprints and increments all derived tables only from those new IDs,
in one transaction. Ordered aggregate updates reduce deadlock risk. Retries after
an ambiguous commit remain idempotent. HikariCP bounds database connections; writer
concurrency is smaller than the pool, reserving some capacity for reads.

The public metrics read sets `jit=off` only within its read transaction. On
the same one-hour window, the original plan with JIT took 430 and 446 ms on
two trials surrounding a 70 ms trial without JIT. Compiling accounted for
207 and 338 ms respectively. The coverage lookup also exposes its one-row bound
to the planner. See the [measured plans](../results/a3-local/performance/window-plan-study.txt).
The personal endpoint and the Metrics endpoint share the same personal aggregates.
For the top-N read, each resort retains at most one result (up to 100 rows). A hit
requires the identical repeatable-read PostgreSQL visibility snapshot, season,
day and N. A new commit changes visibility and the next lookup reads the index.
The API still needs a live database even when rankings can be reused.

## Consistency, failure and recovery

Stats and analytics use persisted data and are eventually consistent. A201 means
broker acceptance, not DB completion. A completed run can be absent until write-behind
commits; database outage returns503. Response query time and newest stored timestamp
are descriptive, not read-your-own-writes guarantees or contiguous watermarks. Reads
within a response use one repeatable-read snapshot. A future optional eventId barrier
could wait for a particular event's commit; it is not implemented or claimed here.

A FULL/WAL local transaction stores dedupe, hot state, ordered notification outbox
and full pending events before broker ACK. Bounded per-resort journals propagate
backpressure when DB recovery cannot catch up. Connection/disk/schema failures
retain tasks, use exponential retry and a shared CLOSED/OPEN/HALF_OPEN breaker.
Explicit permanent data failures are isolated and durably quarantined, then relayed
to RabbitMQ dead queues with confirms. Such rows are reported as failures; hot and
persisted totals can differ and require operator investigation/replay.

Back up PostgreSQL using consistent pg_dump, and back up local journal files only
with the consumer stopped or SQLite's backup mechanism. Restart against preserved
volumes, replay pending writes idempotently and reconcile raw, summary and accepted
counts. Restore PostgreSQL and journals from coordinated recovery points; journal
completion is not a substitute for PostgreSQL backups. Single-host/EBS loss without
replication or a current backup can lose data. Scaling first uses batching and DB
resources; more consumer processes require explicit partition ownership and durable
shared coordination. This implementation retains one owner per ordered resort.
