# PostgreSQL setup and recovery

`schema.sql` is the canonical schema packaged as a consumer-v3 resource by Maven.
Compose mounts it for first initialization; the writer also ensures the schema exists
on first successful connection. Version 2 adds exact skier membership sets for complete UTC minutes. On upgrade,
the trigger and its coverage cutoff are installed in a single transaction.
Queries use raw records before the cutoff. To accelerate that preserved history,
run `backfill-activity.sql` after drain. The script holds a shared raw-table lock,
rebuilds the older summary counts from raw records, and advances coverage atomically.
A second invocation skips rows already covered.

### Yesterday's resort report

Schema version 3 creates the native PostgreSQL materialized view
`resort_daily_lift_totals`. It groups the committed minute totals by UTC scan
date and resort. Each row contains the day's lift-scan count and sum of vertical
meters. Creating the view populates existing history.

`GET /analytics/metrics` includes `yesterdayByResort.date`, `timeZone`,
`lastUpdatedAt` and `resorts`. The client prints these totals after a load test.
The report lists resorts with scans and retains its timestamp on empty days.
An explicit `mostActiveResorts` window from yesterday 00:00 UTC to today 00:00
UTC uses the same snapshot; other windows use their original live query.

The A3 consumer checks for a due refresh at startup and then every
`RESORT_REPORT_REFRESH_SECONDS` (default 300). A unique date/resort index
allows concurrent refresh while readers continue using the previous snapshot.
`lastUpdatedAt` records the start of the last successful refresh in UTC. Its
transaction commits the new view and timestamp together. Late commits for
yesterday appear after the next successful refresh. A failed refresh leaves
the previous report available and the scheduler retries on its next interval.

### PostgreSQL configuration

`init-extensions.sql` enables statement metrics; Compose preloads pg_stat_statements
and enables I/O timing and slow-lock logs. External PostgreSQL needs equivalent
settings, permissions and extension installation before monitoring can succeed.
The local Docker user is convenient for development, not a production least-privilege role.

Run `explain.sql` after representative load to assess plans/selectivity. The design
source is in `DESIGN.md`; latency targets remain measurements, not schema guarantees.

## Consistent backup

```bash
./database/backup-local.sh
```

The file is private and ignored by Git. pg_dump is consistent while ordinary writes
continue, but a recovery point coordinated with the local journal simplifies replay.
To verify a dump, restore into a NEW local database; replace names below:

```bash
docker exec skitrak-a3-postgres-1 createdb -U skitrak skitrak_restore_check
docker exec -i skitrak-a3-postgres-1 pg_restore -U skitrak -d skitrak_restore_check --exit-on-error < database/backups/CHOSEN.dump
```

Compare raw event count/vertical, summary runs/vertical and selected stats against the
source snapshot. A backup without a tested restore is incomplete evidence. Do not
restore over the active database or delete original volumes as part of verification.
The local regression verifies a newly named recovery database and removes only that
verification database after checking it.

For local SQLite, stop consumer-v3 before copying its whole directory or use SQLite's
backup API. A PostgreSQL backup from before journal completion can require replay
from retained raw-event archives; completed local tasks are deleted, so uncoordinated
old backups do not provide zero-data-loss recovery. Production HA/continuous archiving
is a separate deployment decision. Do not claim replication from a single local container.
