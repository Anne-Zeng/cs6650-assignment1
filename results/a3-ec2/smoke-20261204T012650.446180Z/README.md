# Assignment 3 · Oregon EC2 smoke test

On December 3, 2026 at 5:26 p.m. Pacific, the Java client sent 10,000 swipes with 32 threads to one ingest on an existing Oregon `t3.medium`. The client, ingest, RabbitMQ, write-behind consumer and PostgreSQL 17 shared the instance. Traffic used the loopback interface, with no ALB in the request path. The consumer used a 384 MiB Java heap, two DB writers and four pooled connections. PostgreSQL used 128 MiB of shared buffers. The batch limit was 500 events with a 100 ms flush interval.

| Measurement | Result |
|---|---:|
| HTTP successes / attempts | 10,000 / 10,000 |
| Unique PostgreSQL events before → after | 0 → 10,000 |
| Completed journal entries / new dead letters | 10,000 / 0 |
| HTTP acceptance throughput | 384.71 swipes/s |
| End-to-end completion throughput | 372.03 swipes/s |
| Drain and final WebSocket verification | 0.661 s |
| Ready / unacknowledged / pending DB writes, sampled maxima | 0 / 33 / 285 |
| Consumer lag, mean / p95 bucket upper bound | 88.43 ms / 500 ms |
| Write-behind persistence lag, p95 bucket upper bound | 1,000 ms |

The client reconciled ten final resort leaderboards. All 10,000 accepted events reached PostgreSQL. The broker Ready count stayed below 1,000 in all nine monitoring samples. The longest gap was 4.09 seconds. Consumer lag covered all 10,000 events, and p95 fell above 200 ms and at or below 500 ms. The 100 ms lag target was exceeded in the tail.

The database-backed stats endpoint can lag behind an HTTP success while a swipe is queued for persistence. The final metrics call ran after drain. Its complete count verifies eventual delivery. An immediate post-write read can see an earlier count.

## Client evidence

The first capture shows the original client's completion output, the UTC date of the yesterday report and its last-update timestamp. This new deployment received its first swipes on December 4 UTC, so the December 3 UTC report returned an empty list. The second capture shows the client logging 9,510 unique active skiers and the per-second swipe counts.

![Client completion and daily report](client-report.png)

![Client Metrics API output](client-metrics.png)

[Client log](client.log) · [Complete API response](results/analytics-results.json) · [Performance summary](performance.json) · [Run manifest](run.json) · [Time-series samples](monitor/metrics.csv) · [Final leaderboards](results/final-snapshots-1796347642267.json)

## Scheduled refresh verification

With the configured 300-second scheduler, the API's last-update timestamp advanced from 01:25:44 to 01:31:48 UTC on December 4. After the refresh, the 10 resort/date groups in the view matched the raw events on both count and vertical. Together they accounted for 10,000 scans and 2,241,909 m. The UTC-yesterday API response remained empty as expected for a database populated today.

[Before refresh](verification/refresh-before.json) · [After refresh](verification/refresh-after.json) · [SQL comparison](verification/view-vs-events.txt) · [SHA-256 checksums for the 14 original run files](verification/run-files.sha256)
