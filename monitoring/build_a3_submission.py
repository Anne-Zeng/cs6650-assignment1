"""Build the integrated course PDF from formal EC2 logs and the local tuning evidence."""
import json
from pathlib import Path

from build_a3_report import BLUE, GREEN, INK, MUTED, Report
from ec2_report_data import ROOT, collect, read

DATA = ROOT / 'load-tests/results/ec2-formal'
LOCAL = ROOT / 'results/a3-local/performance'
OUTPUT = ROOT / 'output/pdf/assignment3-design-and-performance.pdf'


def main():
    runs, queues, memory = collect()
    DATA.mkdir(parents=True, exist_ok=True)
    (DATA/'measurements.json').write_text(json.dumps(runs, indent=2)+'\n')
    base, stress, end = runs
    names = ['Baseline', 'Stress', 'Endurance']
    doc = Report(OUTPUT)
    doc.footer = 'ASSIGNMENT 3    /    DATABASE DESIGN AND PERFORMANCE    /    DECEMBER 2026'
    doc.pdf.setTitle('SkiTrak | Assignment 3 database design and performance')
    doc.pdf.setAuthor('Fengying Zeng')
    start, group, para, table = doc.start, doc.group, doc.paragraph, doc.table

    start('Database design   /   1 of 2', 'Persisting lift scans',
          'Fengying Zeng  |  CS6650  |  SkiTrak')
    y = group(614, 'Why PostgreSQL', 'The same scan contributes to personal totals, rankings, resort history and distinct-skier windows. PostgreSQL 17 can admit a UUID and update every summary atomically. A key/value store would need additional access paths and coordination across these records. SQLite keeps the local consumer journal durable during PostgreSQL outages.')
    y = table(y, ['Relation or object', 'Key and purpose'], [
        ['swipe_events', 'UUID PK; fingerprint, season, resort/day/skier/lift, run minute, vertical, timestamps'],
        ['skier_day_stats', 'Season/resort/day/skier; runs, cumulative vertical and latest activity'],
        ['skier_lift_stats', 'Season/resort/day/skier/lift; per-lift counts for favorite lift'],
        ['skier_resort_activity', 'Skier/resort; last activity across days and seasons'],
        ['resort_minute_stats', 'UTC minute/resort; scan counts and vertical'],
        ['skier_minute_masks', 'Minute/resort/1,024-ID block; membership bits and swipe counts'],
        ['mask_coverage, schema_version', 'Coverage boundary for exact reads; applied schema versions'],
        ['resort_daily_lift_totals', 'Native materialized view; unique date/resort; scans and cumulative vertical'],
        ['resort_daily_refresh', 'Singleton row tracking the last successful refresh'],
    ], [164, 360])
    y = group(y-6, 'Index selectivity and write cost', 'One skier selects a small fraction of rows, so personal and favorite-lift indexes lead with skier ID. Top 100 fixes season, resort and day, then scans in descending vertical and skier ID order. Visits use the skier-leading primary key. The ingest-time/skier index narrows short raw scans. Wide windows can touch many rows. A persistence-time index serves freshness reads. Maintaining these B-trees adds writes and WAL.')
    group(y, 'Exact windows and historical refresh', 'A statement-level trigger updates minute masks only for newly inserted rows. Covered minutes use bitwise OR across blocks and resorts; partial edges and older uncovered intervals read raw events. A five-minute scheduler refreshes the daily view from resort-minute increments and commits its freshness marker in the same transaction. The client displays the previous UTC date and last update time.')

    start('Database design   /   2 of 2', 'Visibility and recovery',
          'A skier can see a live leaderboard update before their historical stats include that run.')
    y = group(611, 'Read-your-own-writes decision', 'GET /skiers/{id}/stats reads a repeatable-read PostgreSQL snapshot. HTTP 201 acknowledges broker acceptance. Immediately reading stats can return the previous total until the writer commits. Persisted reads work across ingest nodes; a database outage returns 503. The hot Assignment 2 leaderboard continues to serve HTTP/WebSocket updates from the consumer.')
    y = group(y, 'The measured visibility gap', f"On EC2 endurance, the p50/p95/p99 upper bounds from journal admission to completed persistence were {' / '.join(str(n) for n in end['writeBehindMs'])} ms. Acknowledgement and queueing can add time before admission. The client queries Metrics after drain, when counts can be reconciled; that final snapshot cannot establish immediate read-your-own-writes.")
    y = group(y, 'Write-behind and duplicate safety', 'Four dispatch threads feed a separate pool of ten aggregation workers, ordered per resort. SQLite records the event, live standings and notification outbox before broker ACK. Two database writers drain the journal asynchronously. PostgreSQL deduplicates on eventId, checks fingerprints and upserts summaries only for newly inserted IDs in the same transaction. Replaying a committed batch cannot double-count its runs.')
    y = group(y, 'Failures and admission control', 'Transient write failures retain the journal entry and retry with exponential backoff. The database breaker opens after three failures, waits three seconds and tests recovery. A permanent batch error is split to isolate the offending event, which is quarantined and routed with confirmation to resort.N.dead. A confirmed broker policy limits each raw queue to 64 Ready messages; journal limits propagate pressure back to senders.')
    y = group(y, 'Scale and recovery', 'Scale ingest horizontally behind the ALB. Multiple aggregation owners require explicit partition ownership and durable coordination. Back up PostgreSQL with pg_dump and capture the SQLite journal at a consistent recovery point. Restore into an isolated DB, replay retained events and reconcile UUIDs and vertical totals. The restore exercise recovered 61,149 events and 13,702,999 m in both raw and summary data. Volume persistence alone does not cover host loss.')

    start('EC2   /   progressive tests', 'Completed writes through the ALB',
          'Oregon, December 3 Pacific time. A Mac client used the public ALB, two t3.micro ingest nodes, a dedicated t3.medium RabbitMQ host and a t3.medium hosting the consumer and PostgreSQL.')
    y = table(587, ['Run','Threads','New rows','Send min','Completed/s','HTTP 429'],[
        [n,r['threads'],f"{r['events']:,}",f"{r['sendingSeconds']/60:.2f}",f"{r['dbCompletedPerSecond']:,.2f}",f"{r['throttled']:,}"] for n,r in zip(names,runs)
    ],[90,68,95,78,100,93])
    y = group(y-5, 'Counting completed work', 'Each run used fresh UUIDs and retained the preceding dataset. Committed row growth equaled client successes and completed journal entries. All three drained, added zero dead letters or failed writes, and passed the final leaderboard checks. Completed/s divides unique successes by sending, drain and final verification time. The fastest observed unpaced full run reached 2,293.51/s for 436.01 s; longer-run capacity depends on workload and data size.')
    y = table(y, ['Run', 'Node 1 / node 2 confirms', 'DB rows before', 'DB rows after'], [
        [n,' / '.join(f'{v:,}' for _,v in sorted(r['accepted'].items())),f"{r['rowsBefore']:,}",f"{r['rowsAfter']:,}"] for n,r in zip(names,runs)
    ], [83,191,116,134])
    y = group(y-4, 'Write latency percentiles (milliseconds)', 'These are histogram bucket upper bounds obtained by subtracting before/after counts. The transaction includes connection acquisition. Write-behind latency includes time waiting in the durable journal.')
    y = table(y,['Run','DB transaction p50 / p95 / p99','Journal to persistence p50 / p95 / p99'],[
        [n,' / '.join(map(str,r['writeMs'])),' / '.join(map(str,r['writeBehindMs']))] for n,r in zip(names,runs)
    ],[86,213,225])
    group(y-4,'Stress degradation','Increasing concurrency from 128 to 512 raised completed throughput by 4.7%, while the 429 share rose from 0.13% to 0.44% of attempts. The four equal-time stress quarters averaged '+', '.join(f'{v:,.0f}' for v in stress['quarterRps'])+' completed journal rows/s. The final quarter was slower than the second; data size and concurrency both changed across runs.')

    start('EC2   /   stress analysis', 'Load, latency and backpressure',
          'Each point on the curve uses the change in completed journal entries between the samples nearest the boundaries of one quarter of the sending interval.')
    quarters=[(25*(i+1),v) for i,v in enumerate(stress['quarterRps'])]
    doc.chart(44,453,512,119,[('Stress: completed journal rows/s',GREEN,quarters)],
              'One million swipes through two ingest nodes','Percent of sending time elapsed',ymax=3000)
    y=group(386,'Interpreting the curve','The rate peaked in the second quarter and fell about 18% by the last. Both ingest nodes remained active and the final unique-row delta was exact. The run began with 520,000 database rows and ended with 1,520,000. Relative to baseline, median buffer hits fell, block writes increased and more requests encountered admission backoff. These observations support a write-path bottleneck hypothesis; this suite changed both concurrency and starting data volume.')
    y=table(y,['Run','HTTP attempt p50 / p95 / p99 (ms)','Consumer lag mean (ms)','End p95 bound (ms)'],[
        [n,' / '.join(f'{v:.1f}' for v in r['httpMs']),f"{r['consumerLagMeanMs']:.1f}",r['consumerLagEndCumulativeP95']] for n,r in zip(names,runs)
    ],[79,191,140,114])
    y=group(y-4,'What the lag target measures','Consumer lag measures elapsed wall-clock time from ingest to consumer and depends on host-clock alignment. The means use differences in cumulative totals. The last column is the cumulative histogram at run end, so it includes earlier traffic. The means were under 100 ms, while the endurance-end p95 bucket reached 500 ms. The evidence does not establish a consistent sub-100 ms tail.')
    para(44,y,'HTTP attempt latency includes backpressure responses. A publisher confirmation, a consumer acknowledgement and a committed SQL transaction measure different stages. A run is counted as lossless only after successful submissions and the increment in PostgreSQL unique events reconcile.',size=9,leading=13)

    start('EC2   /   queue stability', 'Where pending work accumulated',
          'Ready counts waiting RabbitMQ deliveries. Once journaled, an event can leave the broker and still be waiting for a PostgreSQL commit.')
    for i,(n,series) in enumerate(zip(names,queues)):
        doc.chart(44,516-i*150,513,74,[(n+' Ready',GREEN,series)],'Broker Ready messages  |  '+n,'Minutes since first attempt',ymax=250)
    y=table(165,['Sampled maximum','Baseline','Stress','Endurance'],[
        ['Ready at broker',*[int(r['ready']) for r in runs]],
        ['Unacknowledged at broker',*[int(r['unacked']) for r in runs]],
        ['Pending DB writes',*[f"{r['pending']:,.0f}" for r in runs]],
    ],[197,105,105,117])
    para(44,y,'Ready stayed below 1,000 at sampled points. Both ingest nodes share the ten raw-queue limits. The sampled pending journal rose to 2,945 during endurance and drained at the end.',size=9,leading=12)

    start('EC2   /   endurance', 'The 80% throughput target',
          'Capacity reference fixed before the run: the 1M stress result on the same two-ingest deployment. Retries also consumed paced attempt slots.')
    frac=100*end['dbCompletedPerSecond']/stress['dbCompletedPerSecond']
    first=100*end['first30Rps']/stress['dbCompletedPerSecond']
    y=table(597,['Measure','Result'],[
        ['Reference / configured target',f"{stress['dbCompletedPerSecond']:,.2f} / {end['target']:,.2f} events/s (80%)"],
        ['First 30 min, sampled completed journal rows',f"{end['first30Rps']:,.2f}/s  |  {first:.1f}% of reference"],
        ['Full run, end-to-end completion',f"{end['dbCompletedPerSecond']:,.2f}/s  |  {frac:.1f}% of reference"],
        ['Actual sending / events persisted',f"{end['sendingSeconds']/60:.2f} min  |  {end['events']:,} events"]
    ],[252,272])
    points=[(5*(i+1),v) for i,v in enumerate(end['fiveMinRps'])]
    doc.chart(44,352,510,90,[('5-minute completions/s',GREEN,points),('Configured target',BLUE,[(5,end['target']),(35,end['target'])])],
              'Completed journal rows/s by 5-minute window','Window ending (minutes)',ymax=2000)
    y=group(298,'What the run establishes', 'The duration and integrity checks passed. Throughput fell from about 1,794/s in minutes 5-10 to 1,287/s in minutes 30-35. The average missed the configured target. Pacing schedules a fixed event count, so sending extended beyond the planned 1,800 s; final drain and leaderboard verification took 1.24 s.')
    y=group(y,'Independent local comparison', 'The two-ingest local Docker endurance used a separate measured maximum of 687.69/s and a target of 550.15/s. It completed 990,268 events in 31.21 sending minutes at 528.59/s end-to-end (76.9% of its reference). Its first 30 minutes averaged 494.54/s (71.9%). This local result is reported separately from Oregon.')
    group(y,'A controlled follow-up', 'Keep the 2,293.51/s reference when evaluating changes to this setup. Replay a comparable starting dataset and monitor server CPU credits, storage latency and journal commit time across warm-up and steady load. Change one constraint at a time and compare six successive five-minute windows to 1,834.81/s. A new topology needs its own unpaced reference and endurance result.')

    start('EC2   /   resources', 'Database load and memory',
          'PostgreSQL samples came from database counters; Docker samples came from the actual consumer EC2. The Mac client collected the application time series through SSH tunnels.')
    def row(label,fn): return [label,*[fn(r) for r in runs]]
    y=table(590,['Metric during sending','Baseline','Stress','Endurance'],[
        row('DB statements/s, interval median',lambda r:f"{r['qps']:.1f}"),
        row('Active DB sessions / Hikari waiters, peak',lambda r:f"{r['activeConnections']} / {r['poolWaiting']:.0f}"),
        row('Hikari active, peak / configured limit',lambda r:f"{r['poolActive']:.0f} / 4"),
        row('Current DB lock wait, peak ms',lambda r:f"{r['locks']:.1f}"),
        row('Shared-buffer hit ratio, interval median',lambda r:f"{r['hit']:.2f}%"),
        row('DB container CPU, mean / peak %',lambda r:f"{r['hosts']['db']['cpuMean']:.1f} / {r['hosts']['db']['cpuPeak']:.1f}"),
        row('DB resident container usage, peak MiB',lambda r:f"{r['hosts']['db']['memPeak']:,.0f}"),
        row('DB block reads / writes, decimal GB',lambda r:' / '.join(f'{v:.4f}' for v in r['hosts']['db']['ioGB'])),
        row('Consumer block writes, decimal GB',lambda r:f"{r['hosts']['consumer']['ioGB'][1]:.2f}"),
        row('Host free space, minimum GiB',lambda r:f"{r['diskMin']:.2f}"),
    ],[225,98,98,103])
    doc.chart(44,232,512,80,[('PostgreSQL',GREEN,memory[-1]['db']),('Consumer',BLUE,memory[-1]['consumer'])],
              'Endurance container memory usage (MiB)','Minutes since first attempt',ymax=1600)
    y=para(44,183,'The database grew from roughly 875 to 1,371 MiB of reported memory; the consumer grew from 444 to 692 MiB. Neither showed a long plateau over this interval. A heap profile or a longer same-size repeat would distinguish retention from caches. No sampled Hikari waiters appeared. The longest endurance host-sample gap was 6.36 s.',size=9,leading=12)-7
    para(44,y,'The falling hit ratio, journal backlog and heavy block writes point to a storage/write-path constraint as the dataset grew. Shared host resources can couple consumer and DB performance. CPU-credit, EBS latency and per-stage traces would be needed to isolate causality. CPU can exceed 100% across cores; block I/O is the delta of rounded Docker counters. Monitoring adds SQL calls. Lock duration covers active sampled waits and can miss short waits.',size=9,leading=12)

    start('Tuning and configuration', 'Choosing batch size and flush time',
          'Five local configurations, each with 50,000 swipes, 128 senders and the same seed. The sweep preceded final heap/cache and minute-summary changes.')
    trials=[r for r in read(LOCAL/'baseline-and-tuning.json') if r['events']==50000]
    trials.sort(key=lambda r:(r['batch'],r['flush']))
    y=table(594,['Batch cap','Flush ms','Completed/s','Transaction p95 ms','Write-behind p95 ms'],[
        [r['batch'],r['flush'],f"{r['endToEndRps']:,.2f}",r['writeMs'][1],r['persistenceLagMs'][1]] for r in trials
    ],[76,80,110,125,133])
    y=group(y-6,'Selected setting', 'Batch 500 / 100 ms delivered 1,089.16/s. Relative to the fastest local pair, 100 / 100 ms, throughput fell 5.8% and the write-behind p95 upper bound dropped from 2,000 to 1,000 ms. All EC2 results used 500 / 100 ms. This experiment establishes a tradeoff on the tested local dataset.')
    y=table(y,['Component','Oregon settings used'],[
        ['PostgreSQL 17','128 MiB shared_buffers; pg_stat_statements; track_io_timing on'],
        ['Consumer','384 MiB JVM heap; 4 dispatch threads, 10 resort lanes, 2 DB writers'],
        ['Connections and breaker','Hikari max 4, 2 s acquisition timeout; 3 failures open for 3 s'],
        ['Journal and broker','1,000 pending/resort; 64 Ready/resort; prefetch 32; ACK batch 16'],
        ['Ingest admission','Per-resort high/low 32/16; aggregate high/low 400/200'],
        ['Endpoints and reports','50 queries/s limit; max 2 concurrent queries; refresh every 300 s'],
    ],[150,374])
    y=group(y-7,'Error handling evidence', 'A local permanent-error fixture quarantined the offending event and committed its healthy neighbors. The outage/restart and ambiguous-commit tests exercised retained work and idempotent replay. No new dead letters or failed writes occurred in the three normal EC2 runs.')
    para(44,y,'Configuration sources: deployment/compose.a3.yaml, deployment/.env.a3.example, load-tests/configs/batches.json and consumer-v3/src/main/java/skitrak/consumerv3/PersistenceConfig.java. The Compose defaults use 384 MiB PostgreSQL buffers and a 640 MiB consumer heap locally; the table gives the Oregon overrides.',size=9,leading=12)

    start('Public APIs and repository', 'What the client actually read',
          'After drain the Java client called GET /analytics/metrics through the public ALB. The logged JSON matched the saved API response in all three formal runs.')
    d=ROOT/end['source']
    doc.pdf.drawImage(str(d.parent/'client-metrics.png'),44,369,width=465,height=260,preserveAspectRatio=True,anchor='sw')
    para(44,350,'Figure. Original endurance client stdout showing the active-skier window count and per-second swipe totals. The full response also includes personal totals, favorite lift, leaderboard, visits, minute rates, top skiers/resorts, participation and the UTC-yesterday report with its last refresh time.',size=9,leading=12)
    q=read(LOCAL/'query-probes.json')['latencyMs']
    y=table(279,['Separate local read study, 20 probes','Goal ms','p95 ms','Maximum ms'],[
        [label,goal,f"{q[key]['p95']:.2f}",f"{q[key]['max']:.2f}"] for label,key,goal in [('Own stats (HTTP)','statsHttpMs',200),('Top 100 (query)','leaderboard',100),('Resort visits (query)','visitedResorts',50),('Active skiers (query)','activeSkiers',500)]
    ],[224,83,98,119])
    y=para(44,y,'The first personal request exceeded 200 ms; 19 of 20 met it. The local dataset contained 5,788,610 events. The EC2 refresh smoke test independently matched 10 resort/date groups, 10,000 scans and 2,241,909 m against raw events.',size=9,leading=12)-9
    para(44,y,'Repository: github.com/Anne-Zeng/cs6650-assignment1. Schema and recovery: database/. Consumer: consumer-v3/. Monitoring and report builders: monitoring/. Workloads, tuning and EC2 results index: load-tests/. Raw EC2 logs, screenshots and samplers: results/a3-ec2/formal/.',size=9,leading=12)
    start('Public APIs   /   query reference', 'How to read the query results',
          'One swipe records one lift scan. Each JSON result below reads committed PostgreSQL data. The four latency targets and their local measurements appear on page 9.')
    y = group(604, 'Core queries', 'GET /skiers/{skierID}/stats returns season totals and a breakdown by resort and day. Runs count scans. Vertical sums metres. The favorite lift has the most scans, with the smaller lift ID breaking a tie.')
    y = table(y, ['Metrics input', 'JSON result and meaning'], [
        ['season, resortID, dayID, n', 'leaderboard: up to 100 skiers by vertical, then skier ID for ties'],
        ['skierID', 'visitedResorts: each resort and this skier\'s own last activity there'],
        ['startTime, endTime', 'activeSkiers: distinct skiers across resorts, start inclusive, end exclusive'],
    ], [145, 379])
    y = group(y-5, 'Analytics in GET /analytics/metrics', 'Time windows use the timestamp when ingest received the scan. A skier can appear in several time buckets and still count once in the distinct total for the whole window.')
    y = table(y, ['JSON field', 'How it is calculated'], [
        ['swipesPerSecond / swipesPerMinute', 'Scan count per time bucket, capped at 1,000 buckets per series'],
        ['mostActiveSkiers', 'Top N by cumulative vertical in the window. Runs are also returned.'],
        ['mostActiveResorts', 'Top N by scan count in the window. Vertical is also returned.'],
        ['participation', 'Distinct skiers and scans by UTC weekday and hour'],
    ], [176, 348])
    y = group(y-5, 'Query optimization and connection pooling', 'JDBC prepared statements bind query inputs and batch event inserts. Each resort caches one top-N result, reused only for the same database snapshot, season, day and N. The daily materialized view supplies yesterday\'s resort totals and lastUpdatedAt. HikariCP reuses up to four connections with a two-second acquisition timeout. Capping writers at two leaves capacity for readers.')
    y = group(y, 'Admission and client evidence', 'The consumer admits up to 50 historical queries/s and two concurrent queries in Oregon. An excess request receives HTTP 429 with Retry-After. After drain, the load client saves the Metrics response as analytics-results.json, prints its JSON to client.log and reconciles the increase in persistedEvents with successful submissions. Page 9 reproduces the endurance client output.')
    doc.pdf.save()


if __name__=='__main__':
    main()
