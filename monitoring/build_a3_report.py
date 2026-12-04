#!/usr/bin/env python3
"""Render the Assignment 3 local results, design and grading evidence as one PDF."""
import argparse
import json
from pathlib import Path

from reportlab.lib import colors
from reportlab.lib.pagesizes import letter
from reportlab.pdfbase.pdfmetrics import stringWidth
from reportlab.pdfgen import canvas

WIDTH, HEIGHT = letter
INK, GREEN, MUTED, LIGHT, BLUE = '#142631', '#076653', '#425861', '#e1eae8', '#236fa0'


class Report:
    footer = 'LOCAL DOCKER MEASUREMENTS   /   NOVEMBER 2026'
    def __init__(self, path):
        self.pdf = canvas.Canvas(str(path), pagesize=letter)
        self.pdf.setTitle('SkiTrak | Assignment 3 local performance and design')
        self.page = 0

    def start(self, section, title, sub):
        if self.page:
            self.pdf.showPage()
        self.page += 1
        self.text(44, 751, 'SKITRAK   /   CS6650', 9, GREEN, bold=True)
        self.pdf.setStrokeColor(colors.HexColor(LIGHT))
        self.pdf.line(44, 738, 568, 738)
        self.text(44, 711, section.upper(), 9, GREEN, bold=True)
        self.text(44, 677, title, 25, INK, bold=True)
        self.paragraph(44, 655, sub, 516, 10)
        self.pdf.line(44, 42, 568, 42)
        self.text(44, 28, self.footer, 8, MUTED)
        self.text(540, 28, str(self.page).zfill(2), 9, GREEN, bold=True)

    def text(self, x, y, s, size=10, color=INK, bold=False):
        self.pdf.setFillColor(colors.HexColor(color))
        self.pdf.setFont('Helvetica-Bold' if bold else 'Helvetica', size)
        self.pdf.drawString(x, y, str(s))

    def paragraph(self, x, y, s, width=520, size=10, leading=15):
        line = ''
        for word in s.split():
            candidate = (line+' '+word).strip()
            if line and stringWidth(candidate, 'Helvetica', size) > width:
                self.text(x, y, line, size, MUTED)
                y -= leading
                line = word
            else:
                line = candidate
        self.text(x, y, line, size, MUTED)
        return y-leading

    def group(self, y, title, content):
        self.text(44, y, title, 13, GREEN, True)
        return self.paragraph(44, y-21, content)-18

    def table(self, y, labels, rows, widths):
        for n, row in enumerate([labels, *rows]):
            if n == 0 or n % 2 == 0:
                self.pdf.setFillColor(colors.HexColor(GREEN if n == 0 else '#f0f5f4'))
                self.pdf.rect(44,y-6,sum(widths),22,fill=1,stroke=0)
            x = 44
            for s, width in zip(row,widths):
                size = 9
                while stringWidth(str(s),'Helvetica-Bold' if n == 0 else 'Helvetica',size) > width-8:
                    size -= .25
                self.text(x+5,y+1,s,size,'#ffffff' if n == 0 else INK,n == 0)
                x += width
            y -= 22
        return y-8

    def chart(self, x, y, w, h, series, title, xlabel, ymax=None):
        self.text(x, y+h+15, title, 10, INK, True)
        xmin = min(xx for _,_,points in series for xx,_ in points)
        xmax = max(xx for _,_,points in series for xx,_ in points)
        ymax = ymax or max(1,max(yy for _,_,points in series for _,yy in points))*1.08
        for frac in (0, .5, 1):
            yy = y+h*frac
            self.pdf.setStrokeColor(colors.HexColor(LIGHT))
            self.pdf.line(x+30, yy, x+w, yy)
            self.text(x, yy-2, f'{ymax*frac:,.0f}', 7, MUTED)
        for label,color,points in series:
            self.pdf.setStrokeColor(colors.HexColor(color))
            path = self.pdf.beginPath()
            for i,(xx,yy) in enumerate(points):
                px = x+30+(w-30)*(xx-xmin)/max(.001,xmax-xmin)
                py = y+h*yy/ymax
                if i == 0: path.moveTo(px,py)
                else: path.lineTo(px,py)
            self.pdf.setLineWidth(1.2)
            self.pdf.drawPath(path)
        self.text(x+30,y-12,f'{xmin:.0f}',7,MUTED)
        self.text(x+w-18,y-12,f'{xmax:.0f}',7,MUTED)
        self.text(x+w/2-13,y-12,xlabel,7,MUTED)
        xx=x+30
        for label,color,_ in series:
            self.text(xx,y-25,label,8,color,True)
            xx += stringWidth(label,'Helvetica-Bold',8)+16


def read(path):
    return json.loads(Path(path).read_text())


def traces(run, key):
    data = [json.loads(line) for line in (Path(run['run'])/'monitor/samples.jsonl').open()]
    start = run['firstAttemptEpoch']
    return [((s['timestamp']-start)/60, key(s)) for s in data
            if start<=s['timestamp']<=run['lastResponseEpoch']]


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--measurements',required=True)
    p.add_argument('--queries',required=True)
    p.add_argument('--screenshot',required=True)
    p.add_argument('--output',required=True)
    args=p.parse_args()
    runs=read(args.measurements)
    tuning=[r for r in runs if '/batch-sweep/' in r['run']]
    order={'baseline': 0, 'stress': 1, 'endurance': 2}
    formal=sorted((r for r in runs if '/final/' in r['run'] and '/balanced-endurance/' not in r['run']),
                  key=lambda r: order[Path(r['run']).name.split('-')[0]])
    first_stress=next(r for r in runs if '/final/' not in r['run'] and '/stress-' in r['run'])
    initial_endurance=formal[-1]
    matched=next((r for r in runs if '/balanced-endurance/' in r['run']),None)
    endurance=matched or initial_endurance
    formal[-1]=endurance
    identical_build=len(formal)==3
    if not identical_build:
        formal.insert(1,first_stress)
    labels=['500K single','1M balanced' if identical_build else '1M earlier build','Endurance']
    assert len(formal)==len(labels) and 'endurance-' in endurance['run']
    doc=Report(args.output)
    doc.start('Design / 1 of 2','Persistence and data model',
              'PostgreSQL serves historical reads. Each resort has one ordered SQLite journal for hot standings and pending durable work.')
    y=doc.group(600,'Why PostgreSQL','The workload combines precise time ranges, exact distinct counts, ranked results and additive aggregates. A relational transaction can commit the raw UUID and all dependent updates together. A key-value store would require separate access paths and a recovery protocol for partial updates.')
    y=doc.group(y,'Ingest and acknowledgement','Tomcat publishes each swipe to its resort queue and waits for RabbitMQ confirmation before returning HTTP 201. The ordered resort worker deduplicates the event, updates its leaderboard and records the full pending write plus changed snapshots in one SQLite WAL transaction. It confirms the snapshot relay before acknowledging the delivery.')
    y=doc.group(y,'Historical records and summaries','swipe_events has a UUID primary key, semantic fingerprint, season, resort, day, skier, lift, vertical, run minute and two timestamps. skier_day_stats holds runs, vertical and last activity per skier, resort and day. skier_lift_stats adds lift to that key for favorite-lift queries. skier_resort_activity stores the latest visit per skier and resort. resort_minute_stats stores swipes and vertical by resort and UTC minute.')
    y=doc.group(y,'Exact time windows','skier_minute_masks stores membership and swipe counts for each minute, resort and 1,024-ID block. An AFTER INSERT statement trigger processes newly inserted events in the raw transaction. For [start,end), complete covered minutes use bitwise OR across blocks and resorts. Partial minutes and older unbackfilled intervals read raw events. Unioning membership before counting deduplicates a returning skier.')
    doc.group(y,'Indexes and cost','The time/skier index narrows raw boundary scans. The persisted-time index supplies freshness. Skier-leading indexes support personal reads, and the resort/day/vertical/skier ordering supports Top 100 with deterministic ties. Extra B-trees and membership updates consume write I/O. The measured resource and latency tables show that cost on a growing database.')
    doc.start('Design / 2 of 2','Consistency and recovery',
              'The leaderboard updates while the historical store catches up. A complete benchmark waits for both paths and verifies the exact persisted count.')
    y=doc.group(600,'Read after a swipe','GET /skiers/{id}/stats reads PostgreSQL in a repeatable-read transaction. A skier can see the previous total immediately after HTTP 201. An outage returns 503. GET /analytics/metrics uses the same snapshot semantics and returns core and analytics results. WebSockets continue to use the hot leaderboard.')
    y=doc.group(y,'Concurrency and idempotence','Message dispatch, aggregation and PostgreSQL writes use separate executors. One task owns a resort batch. Writers stage prepared inserts, collect the UUIDs newly inserted, check fingerprints, then update summaries in the same transaction. If the process crashes after remote commit, replay of its journal rows contributes no additional runs.')
    y=doc.group(y,'Permanent failures and downstream pressure','A permanent database error splits the failed batch. Healthy subranges can still commit together. A single offending event goes into a durable failure outbox, followed by mandatory routing and publisher confirmation to resort.N.dead. Unknown storage errors retain work and back off. A full local journal holds deliveries unacknowledged until space returns. Queue admission and broker reject-publish apply across ingest nodes.')
    y=doc.group(y,'Capacity and scaling','The Mac has eight logical CPUs and 8 GiB of RAM. Docker shares eight CPUs and 3.83 GiB. Ten resort lanes share ten aggregation threads. The selected write configuration uses two writers, four pooled connections, batches of up to 500 and a 100 ms flush timer. The database breaker opens after three failures for three seconds. Scale ingest horizontally behind the proxy. More aggregation processes require partition ownership and coordinated durable state.')
    doc.group(y,'Recovery and operating limits','Use a consistent pg_dump and test pg_restore in an isolated database. Coordinate the database recovery point with SQLite backups and retained events. Restore and replay the journal, then reconcile UUIDs, runs and vertical totals. The current single-host volumes protect against a process restart. Host loss requires external durable backups or replication. The repository includes a tested restore and outage/restart evidence.')
    doc.start('Performance / progressive loads','Throughput and correctness',
              'DB-completed rate uses accepted events divided by elapsed sending plus pipeline drain and final WebSocket verification. Every row below reconciled to PostgreSQL.')
    y=doc.table(595,['Run','Threads','Events','Seconds*','HTTP/s','DB-complete/s'],[
        [name,r['threads'],f"{r['events']:,}",f"{r['sendingSeconds']:,.1f}",f"{r['httpRps']:,.1f}",f"{r['endToEndRps']:,.1f}"] for name,r in zip(labels,formal)],
        [105,53,89,79,88,108])
    version_note=('All three used the same ingest and write build. The final public read probes ran after a read-path revision.' if identical_build else 'The 1M stress run preceded the final cooldown, heap, DB cache and exact-minute changes. Baseline and endurance use the same write build.')
    y=doc.paragraph(44,y,'*Active sending includes warmup and retries. Data accumulated between runs. '+version_note+' All had a 1,000-row journal limit per resort. The baseline uses one ingest. Stress and endurance use two ingests behind Apache round-robin.')-17
    y=doc.table(y,['Run','POST p50/95/99 ms','DB txn p50/95/99 ms','Journal lag p50/95/99 ms'],[
        [name,' / '.join(f'{v:.1f}' for v in r['httpMs']),' / '.join(map(str,r['writeMs'])),' / '.join(map(str,r['persistenceLagMs']))] for name,r in zip(labels,formal)],
        [104,132,135,151])
    y=doc.paragraph(44,y,'POST times include all measured HTTP attempts. Database transaction and journal-to-completion percentiles are histogram bucket upper bounds. The latter includes batching, scheduling and persistence. Retry sleeps and client permit waiting are outside individual HTTP attempt time.')-17
    y=doc.table(y,['Run','HTTP 429','Ready peak','Unacked peak','Journal peak','Drain s'],[
        [name,f"{r['throttles']:,}",int(r['peakReady']),int(r['peakUnacked']),f"{r['peakPending']:,.0f}",f"{r['drainSeconds']:.2f}"] for name,r in zip(labels,formal)],
        [105,80,82,92,88,75])
    y=doc.paragraph(44,y,'All three runs ended with zero final failures, zero newly quarantined messages and zero pending work. The client verified the final HTTP and WebSocket rankings for all ten resorts. Monitoring maxima are samples. The broker policy provides the independent limit of 64 Ready per resort.')
    if matched:
        doc.paragraph(44,y-8,f"The first endurance run used the single-ingest reference of {formal[0]['endToEndRps']:,.2f} rows/s. It completed {initial_endurance['events']:,} unique rows at {initial_endurance['endToEndRps']:,.2f}/s, below its {initial_endurance['targetAttemptRps']:,.2f} target. The endurance row above uses the subsequent 1M stress reference measured on the same two-ingest route.")
    doc.start('Performance / stress and tuning','Pressure across two ingests',
              'The 1M stress case sends requests to a single loopback proxy. Independent counters at both upstreams establish actual distribution.')
    stress=formal[1]
    nodes=stress['nodeConfirmations']
    y=doc.group(598,'Confirmed publishes by upstream',' and '.join(f'{name} confirmed {n:,}' for name,n in nodes.items())+'. The proxy routes each HTTP request by request count. Both nodes publish to the same ten capped raw queues.')
    doc.chart(44,456,524,70,[('Ready',GREEN,traces(stress,lambda s:s['consumer']['queueReady'])),('Unacknowledged',BLUE,traces(stress,lambda s:s['consumer']['inFlight']))], 'RabbitMQ and local unacknowledged deliveries, sampled messages','minutes',640)
    doc.chart(44,320,524,72,[('Pending PostgreSQL writes',GREEN,traces(stress,lambda s:s['consumer']['pendingDatabaseWrites']))],'Durable journal, pending rows','minutes')
    rates=' / '.join(f'{v:,.0f}' for v in stress['quarterDbRps'])
    y=doc.paragraph(44,271,f'DB journal completion rates across successive quarters were {rates} rows/s. Intervals use the nearest monitor samples. Database and SQLite I/O, consumer work, client throttling and the growing tables all affect throughput.')-12
    y=doc.table(y,['Batch / flush ms','DB-complete/s','Observed rows/commit','Journal p95 ms'],[
        [f"{r['batch']} / {r['flush']}",f"{r['endToEndRps']:,.1f}",f"{r['actualBatch']:.1f}",r['persistenceLagMs'][1]] for r in sorted(tuning,key=lambda r:(r['batch'],r['flush']))],
        [130,115,150,127])
    doc.paragraph(44,y,'Each tuning case used 50,000 events, 128 threads and the same seed. The consumer restarted between cases and data accumulated. The selected 500/100 setting balances throughput with the lower journal-lag bucket. Low per-resort arrival rates often trigger the timer before a batch fills.',size=9,leading=12)
    doc.start('Performance / endurance','Sustained load and resources',
              'The load generator paces attempts. A retried request consumes a slot. Host disk and both container memory series are sampled throughout.')
    capacity=stress['endToEndRps'] if matched else formal[0]['endToEndRps']
    reference='two-ingest stress test' if matched else 'single-ingest baseline'
    first30=endurance['firstThirtyMinutes']['dbRps']
    y=doc.group(598,'Delivered rate',f"The final {reference} sustained {capacity:,.2f} rows/s. The 80% target was {endurance['targetAttemptRps']:,.2f} attempts/s. The first 30 minutes delivered about {first30:,.0f} DB rows/s. All {endurance['events']:,} events took {endurance['sendingSeconds']/60:.2f} sending minutes, at {endurance['endToEndRps']:,.2f} DB rows/s including drain ({100*endurance['endToEndRps']/capacity:.1f}% of the reference).")
    def memory(role):
        from summarize_a3 import byte_count
        return lambda s: byte_count(next(x['MemUsage'] for x in s['docker'] if x['Name']==f'skitrak-a3-{role}-1').split('/')[0])/2**20
    doc.chart(44,430,524,75,[('Consumer',GREEN,traces(endurance,memory('consumer'))),('PostgreSQL',BLUE,traces(endurance,memory('postgres')))],'Container working memory (MiB)','minutes')
    doc.chart(44,290,524,77,[('Journal',GREEN,traces(endurance,lambda s:s['consumer']['pendingDatabaseWrites'])),('Ready',BLUE,traces(endurance,lambda s:s['consumer']['queueReady']))],'Pending database rows and broker Ready messages','minutes')
    y=doc.table(231,['Run','DB CPU mean/peak %','DB memory peak MiB','QPS median','Buffer hit %'],[
        [name,f"{r['resources']['postgres']['cpuMean']:.0f} / {r['resources']['postgres']['cpuPeak']:.0f}",f"{r['resources']['postgres']['memoryMiBPeak']:.0f}",f"{r['dbQpsMedian']:.0f}",f"{100*r['hitRatioMedian']:.2f}"] for name,r in zip(labels,formal)],[105,132,124,76,85])
    pg=endurance['resources']['postgres']
    start,end=endurance['fiveMinuteWindows'][0],endurance['fiveMinuteWindows'][-1]
    doc.paragraph(44,y,f"The first and last full five-minute windows averaged {start['dbRps']:.0f} and {end['dbRps']:.0f} DB rows/s. Median consumer memory moved from {start['consumerMedianMiB']:.0f} to {end['consumerMedianMiB']:.0f} MiB. DB block I/O totaled {pg['blockIoDeltaGB'][0]:.2f} GB read and {pg['blockIoDeltaGB'][1]:.2f} GB written. Peak active DB connections: {endurance['activeConnectionsPeak']:.0f}. The pool had at most {endurance['poolWaitPeak']:.0f} waiting and {endurance['poolActivePeak']:.0f} active. Peak sampled lock wait was {endurance['lockWaitMsPeak']:.1f} ms. Free host space reached {endurance['hostMinFreeGiB']:.2f} GiB. Short waits can fall between samples.",size=9,leading=12)
    doc.paragraph(44,82,f"The wall clock spanned {endurance['firstToLastAttemptWallSeconds']/60:.2f} minutes between first attempt and last response. The longest gap between host samples was {endurance['longestSampleIntervalSeconds']:.1f} seconds. The charts connect observations across gaps.",size=8,leading=10)
    doc.start('Verification / query targets','Persisted reads at scale',
              'The probe replays 20 sequential requests on a fixed one-hour window after drain, rotating skier and resort. Timings include the first read in that series.')
    q=read(args.queries); latency=q['latencyMs']
    checks=[('Own stats, full HTTP','statsHttpMs',200),('Top 100, query','leaderboard',100),('Visited resorts, query','visitedResorts',50),('Window distinct, query','activeSkiers',500)]
    y=doc.table(594,['Requirement','Target ms','p50 ms','p95 ms','Max ms','p95 result'],[
        [label,f'< {goal}',f"{latency[key]['p50']:.2f}",f"{latency[key]['p95']:.2f}",f"{latency[key]['max']:.2f}",'Pass' if latency[key]['p95']<goal else 'Miss'] for label,key,goal in checks],
        [156,70,66,66,72,92])
    worst=max(r['queryLatencyMs']['activeSkiers'] for r in formal)
    y=doc.paragraph(44,y,f"The database held {q['persistedEvents']:,} raw rows. The window contained {q['distinctSkiers']:,} distinct skiers. Combined Metrics HTTP p95 was {latency['metricsHttpMs']['p95']:.1f} ms, including the additional analytics. The slowest post-load distinct query in the three client logs was {worst:.1f} ms. The table reports the separate drained series after read tuning. A bounded leaderboard cache can reuse rows only under the same PostgreSQL snapshot, resort, season, day and N.")-20
    doc.text(44,y,'Client stdout after the endurance run',13,GREEN,True)
    doc.pdf.drawImage(args.screenshot,44,y-249,width=460,height=246,preserveAspectRatio=True,anchor='sw')
    doc.paragraph(44,y-271,'Browser capture of the actual client.log. The viewport shows the distinct-skier count and timestamped swipe rates returned by the public Metrics API. Full JSON responses, exact-count checks, raw samples and per-attempt CSVs are in each run directory.',size=9,leading=13)
    doc.start('Verification / grading feedback','Dead letters and admission control',
              'Three previously lost-point cases have local evidence. Results preserve the distinction between a bounded queue and a short wait.')
    final_base=formal[0]
    y=doc.group(594,'1. A permanently failing event','A fixture-only PostgreSQL constraint rejected a single valid-format swipe. The confirmed persistent copy reached resort.1.dead. Two healthy neighbors committed, the failed skier had zero persisted runs, and the resort continued accepting work. A separate broker test covered malformed payloads. The integration test also stopped PostgreSQL and restarted the consumer, then verified exact replay after recovery.')
    y=doc.group(y,'2. High concurrency on one ingest',f"The final single-ingest run used {final_base['threads']} sender threads and {final_base['events']:,} events. Sampled Ready peaked at {final_base['peakReady']:.0f} overall and {final_base['peakReadyPerResort']:.0f} for one resort. The journal peaked at {final_base['peakPending']:,.0f} pending writes. DB rows and final boards reconciled after drain.")
    comparison=(f"The earlier 1M run incurred {first_stress['throttles']:,} throttled attempts, compared with {stress['throttles']:,} on the final build." if identical_build else f"The 1M run incurred {stress['throttles']:,} HTTP 429s. The final balanced endurance run confirmed {endurance['events']:,} events and incurred {endurance['throttles']:,} HTTP 429s at its paced rate. The loads differ.")
    y=doc.group(y,'3. Concurrency through the load balancer',f"The two-node 1M stress test observed {stress['peakReady']:.0f} Ready in total and {stress['peakReadyPerResort']:.0f} in one queue. Broker inspection confirmed the reject-publish policy on all ten raw queues. "+comparison)
    y=doc.group(y,'Measured changes and limits','The later revision limits the consumer heap to 640 MiB, gives PostgreSQL 384 MiB shared buffers and preserves batch commits while a full journal drains. Changes were evaluated together as the dataset grew. The tuning sweep preceded the heap, cache and minute-summary changes. The measured choice is local to this setup.')
    doc.group(y,'Reproduction and independent checks','See README_A3.md, REQUIREMENTS_A3.md and results/a3-local/performance. The load build passed 136 Java tests. The read revision passed 137, including eight against PostgreSQL. Four Python policy tests also passed. The evidence directory contains raw benchmark paths, broker rules, exact reconciliation, query samples, build identity and fault results.')
    doc.pdf.save()


if __name__=='__main__':
    main()
