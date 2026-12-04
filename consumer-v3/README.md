# Assignment 3 consumer

Independent fork of the tested A2 ordered consumer; A2 remains in `/consumer`.
The main class is `skitrak.consumerv3.ConsumerMain`. No AWS deployment is performed.

## Local start

From the repository root, with Java 11, Maven and Docker Desktop:

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/amazon-corretto-11.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
./deployment/local-a3-up.sh
```

The script creates private, ignored `deployment/.env.a3` credentials only if absent,
builds the Java artifacts and isolated Docker project `skitrak-a3`, installs the
shared RabbitMQ capacity policy, and preserves volumes between restarts.
All exposed ports bind to localhost. Ingest:18280/18282; consumer:18281;
PostgreSQL:15433; RabbitMQ management:18272. Stop using:

```bash
docker compose --env-file deployment/.env.a3 -f deployment/compose.a3.yaml stop
```

Do not delete volumes to fix failed tests. Do not mix A2 and A3 consumer processes
on the same queues or SQLite directory. A3 uses new volumes and a season-specific
journal directory. Existing A2 history is not silently imported.

## Guarantees and boundaries

1. The broker dispatch pool (`message-consumer`), ordered aggregation pool
   (`resort-worker`) and DB writer pool (`db-writer`) are separate.
2. A SQLite FULL/WAL transaction dedupes eventId, applies the hot leaderboard,
   stores every changed snapshot/outbox row, and stores the complete raw event in
   `pending_writes`. ACK follows durable admission and confirmed leaderboard relay.
3. DB writers flush each resort when its batch is full OR its oldest event reaches
   the flush interval. One writer owns a resort at a time; PostgreSQL writers can
   operate different resorts concurrently. Actual batch sizes depend on traffic.
4. PostgreSQL commits raw unique events and derived counters in one transaction.
   Only newly inserted UUIDs increment counters. Crash after remote commit and
   before local deletion replays safely. Conflicting fingerprints are rejected.
5. Permanent SQLSTATE 23000/23514/22003/22008 failures bisect a rolled-back batch until the failed event is isolated. Healthy subranges still commit in batches. Local
   `failed_writes` is durable, and the owning RabbitMQ lane publishes a persistent,
   mandatory/confirmed copy to `resort.N.dead`, then marks that notification sent.
   Crash at this boundary may duplicate a dead-letter copy. It never authorizes
   skipping healthy neighbors. Dead writes were already applied to the hot board:
   expose that discrepancy and investigate; do not report it as lossless success.
6. Unknown SQL failures retain tasks, back off exponentially and share a breaker.
   At the journal limit, the resort holds unacknowledged deliveries and waits for writer capacity. Other resort subscriptions keep their broker connection. Prefetch and Ready limits propagate ingest429. Local memory/task queues and pending journal rows
   have bounds. Historical inbox/raw data grow by design and require disk monitoring.
7. `/drain` includes pending DB writes, in-flight writer batches (their rows remain
   pending until completion), confirmed-notification outboxes and fresh broker state.
   Quarantined rows remain visible as failures, not successful persisted swipes.

## APIs

- `GET /skiers/{id}/stats?season=2026&resortID=1&dayID=1`: persisted totals,
  favorite lift (ties: smaller liftID), day groups and visited resorts.
- `GET /analytics/metrics?skierID=1&season=2026&resortID=1&dayID=1&n=100&startTime=...&endTime=...`:
  every core query plus second/minute rates, top skiers by vertical, top resorts
  by swipe count and UTC weekday/hour participation. Window is `[start,end)` and
  at most31days. Rate series are capped at1000buckets with explicit truncation flags.
- Both endpoints are proxied through ingest. PostgreSQL is the source of these reads;
  they are eventually consistent. No default read-your-own-writes guarantee is claimed.
  One repeatable-read DB transaction prevents mixing database snapshots within a response.
  `snapshot.queried_at` is query time, not a promise that all earlier accepted work persisted.
  `latest_persist_record_time` is only a stored timestamp, not a contiguous watermark.
- `GET /metrics`: operational metrics, journal age/depth, writer/transaction/lag
  histograms (bucket upper bounds), circuit state and pool utilization.
- `GET /database/metrics`: PostgreSQL counters, statement calls, buffers, connections,
  sampled current lock waits and DB size. Uses `pg_stat_statements` (enabled locally).
- `GET /leaderboards/{resort}?dayID=1`: existing hot authoritative A2 snapshot.

Ops/admin endpoints remain private. Persisted queries are rate/concurrency limited
(at most2concurrent queries, reserving HTTP workers for hot reads/health); DB failure
returns503 rather than silently falling back to an inconsistent in-memory answer.

## Configuration

Defaults: season2026, DB batch500/flush100ms,2writers,4connections,2s acquisition
limit,3failures open the breaker for3s, query50/s. Standalone journal bound2000/resort;
Normal Compose runs use 1,000 pending rows per resort. The five-case sweep uses a common
10,000-row limit so large batches have room to fill, then restores the initial limit. Rabbit policy
bounds raw Ready64/resort, prefetch32, ACK batch16 in Compose. Retain normal WAL,
fsync and synchronous_commit durability; no performance shortcut disables them.

See `database/DESIGN.md`, `load-tests/README.md`, and `results/a3-local` for evidence.

Local Compose caps the consumer heap at 640 MiB and assigns PostgreSQL 384 MiB shared buffers. Override them with `A3_CONSUMER_HEAP` and `A3_PG_SHARED_BUFFERS`.
