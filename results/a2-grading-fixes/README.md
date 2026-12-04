# Grading-feedback regression, 2026-11-26

These are new local Docker regressions, not replacement EC2 benchmark results. The previous
submission/evidence remains untouched. Source hashes and build logs identify the tested Java code.

## Behavior fixed

- Every changed Top-N produces its own ordered snapshot/version/outbox row. Three100ft
  increments retain100,200,300, including when committed together. SQL statements and
  grouped commits/confirms remain optimized; business updates are not coalesced.
- Malformed/conflicting/overflowing messages are persistently published to the quarantine
  exchange with mandatory routing and confirms before settling the original delivery.
  Missing routes/confirms retain the original. A crash can duplicate a quarantine copy,
  but the original is not deliberately discarded before confirmed storage.
- Unknown SQL failures retain/retry original messages. A rollback-only write probe no
  longer authorizes dead-lettering valid swipes. A real SQLite trigger failure is tested.
- Mixed normal/batched ACKs and quarantine settlements are tested, including the confirm
  boundary. Quarantine is not included in successful business aggregation.
- Stale, failed, incomplete or absent depth samples reject new admission. Local reservations,
  per-resort32/16 and aggregate400/200 hysteresis reduce bursts; no distributed-quota claim.
- Broker policy caps Ready at64perrawqueue /640aggregate regardless of ingest count.
  Migration refuses nonempty queues and never deletes/redeclares them. Prefetch32 defaults
  to at most320unacked across the ten active subscriptions; overrides change that bound.
- Client AIMD preserves UUID across429, respects retry hints and bounds permit/backoff waiting.

## Automated checks

`build.log`, `unit-tests.json`: **85Java tests,0failures/errors/skips**:
common6,server24,consumer25,client30. Three Python deployment-policy tests also pass.
They cover safe migration, idempotent policy verification and exact raw-queue matching.

`integration.json`: actual RabbitMQ4.1 + Java11/Tomcat9, in separate `skitrak-fixes`
containers/volumes and loopback181xx ports. Normal project containers/data were not replaced.
For each case, stop the consumer, issue1200valid events with128concurrent HTTP workers,
then resume processing and replay the same identities. All1200unique events and expected
Top20 results were checked for all ten resorts in every case.

| Ingest nodes used | First-pass201 | First-pass429 | Ready while consumer stopped |
|---|---:|---:|---:|
|1|355|845|355|
|2|369|831|369|
|4|564|636|564|

Immediate broker CLI counts, rather than sampled Management graphs, verify every raw
queue <=64 and the total <=640. A real malformed JSON message reached `resort.3.dead`,
retaining its body/messageId, persistent delivery mode and quarantine metadata. A subsequent
valid event still reached both nodes' live WebSocket subscribers.

`java-512/client.log`:10000valid swipes with512configured sender threads, zero final failures,
586429responses/retries, zero backpressure-deadline failures. AIMD reduced the limit as low
as27 and ended at37. All final unique counts and HTTP/WebSocket standings reconciled.
Recorded local ingest throughput1543.83/s and end-to-end1440.10/s are smoke observations,
not claimed EC2 capacity or optimal settings.

`java-512-monitor.*` contains raw monitoring during this short run. Management samples show
Ready0 but may miss short spikes/reflect delayed broker statistics; do not treat that number
as an exact peak. The stopped-consumer CLI measurements above independently test the bound.
Lag histograms include earlier deliberate outage cases, so they are not isolated latency
measurements for the Java run. No <100ms lag claim is made.

## Reproduce

Build from the repository root. Use a local-only env file with broker credentials:

```bash
mvn verify
python3 -m unittest discover -s deployment -p 'test_*.py'
python3 monitoring/verify_grading_fixes.py --env-file deployment/.env --day-base 300
```

Use an unused day range each time. The harness only controls its fixed local test project,
never deletes volumes, and restores its consumer even if a test fails. It builds Docker
images from the Maven artifacts; it does not provision or mutate AWS resources.

Remaining evidence: re-run256/512client configurations on1/2/4EC2ingests, required500K/1M
workloads, real ALB distribution/stickiness and resource/lag monitoring. Preserve source/config
identity with each run. Bounded Ready capacity does not itself prove the100ms lag target.
