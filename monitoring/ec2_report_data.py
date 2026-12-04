"""Reduce the formal Oregon runs into auditable, run-scoped report measurements."""
import csv
import gzip
import json
import re
from datetime import datetime
from pathlib import Path
from statistics import mean, median

from summarize_a3 import byte_count, latency

ROOT = Path(__file__).resolve().parents[1]
FORMAL = ROOT / 'results/a3-ec2/formal'
MODES = ['baseline', 'stress', 'endurance']


def read(path):
    return json.loads(path.read_text())


def read_lines(path):
    with path.open() as src:
        return [json.loads(line) for line in src]


def attempt_bounds(folder):
    path, = (folder/'results').glob('swipes-*.csv.gz')
    lo, hi = float('inf'), 0
    with gzip.open(path, 'rt') as src:
        for row in csv.DictReader(src):
            start = datetime.fromisoformat(row['timestamp'].replace('Z', '+00:00'))
            end = datetime.fromisoformat(row['responseTimestamp'].replace('Z', '+00:00'))
            lo = min(lo, start.timestamp())
            hi = max(hi, end.timestamp())
    return lo, hi


def analyze(folder):
    run = read(folder/'run.json')
    before = read(folder/'consumer-before.json')
    after = run['consumerAfter']
    start, end = attempt_bounds(folder)
    all_samples = read_lines(folder/'monitor/samples.jsonl')
    samples = [s for s in all_samples if start <= s['timestamp'] <= end]
    resources = [s for s in read_lines(folder.parent/'ec2-resources.jsonl') if start <= s['timestamp'] <= end]
    with (folder/'monitor/metrics.csv').open() as src:
        sql = [r for r in csv.DictReader(src) if start <= float(r['timestamp']) <= end]
    def values(key):
        return [float(r[key]) for r in sql if r[key]]
    def point(t):
        return min(all_samples, key=lambda s:abs(s['timestamp']-t))
    def db_rate(x, y):
        a, b = point(x), point(y)
        rows = b['consumer']['writeBehind']['completedJournalRows'] - a['consumer']['writeBehind']['completedJournalRows']
        return rows / (b['timestamp'] - a['timestamp'])
    timing = read(folder/'results/ingest-timing.json')
    metrics = read(folder/'results/analytics-results.json')
    stdout = (folder/'client.log').read_text()
    http = stdout.split('--- HTTP attempt latency ---')[1].split('---')[0]
    logged, _ = json.JSONDecoder().raw_decode(stdout.rsplit('--- Assignment 3 persisted core and analytics query results ---',1)[1].lstrip())
    rows_before = read(folder/'results/database-before.json')['persistedEvents']['count']
    rows_after = metrics['persistedEvents']['count']
    a, b = before['writeBehind'], after['writeBehind']
    assert run['passed'] and after['drained'] and logged == metrics
    assert rows_after - rows_before == timing['successful'] == run['events'] == b['completedJournalRows']-a['completedJournalRows']
    hosts = {}
    mem_traces = {}
    for role, name in [('db','skitrak-a3-postgres-1'), ('consumer','skitrak-dist-a3-consumer')]:
        snapshots = [next(c for c in s['containers'] if c['Name']==name) for s in resources]
        mem = [byte_count(c['MemUsage'].split('/')[0])/2**20 for c in snapshots]
        cpu = [float(c['CPUPerc'].rstrip('%')) for c in snapshots]
        io = [[byte_count(v) for v in s['BlockIO'].split('/')] for s in (snapshots[0],snapshots[-1])]
        hosts[role] = dict(memFirst=mem[0],memLast=mem[-1],memPeak=max(mem),cpuMean=mean(cpu),cpuPeak=max(cpu),
                           ioGB=[(y-x)/1e9 for x,y in zip(*io)])
        mem_traces[role]=[((s['timestamp']-start)/60,m) for s,m in zip(resources, mem)]
    duration = end-start
    lag_samples = after['consumerLagSamples']-before['consumerLagSamples']
    lag_mean = (after['consumerLagAvgMs']*after['consumerLagSamples']-before['consumerLagAvgMs']*before['consumerLagSamples'])/lag_samples
    notes = dict(mode=run['mode'],source=str(folder.relative_to(ROOT)),threads=run['threads'],events=run['events'],
        accepted=run['confirmedPerNode'],rowsBefore=rows_before,rowsAfter=rows_after,**timing,
        deadLetters=after['deadLettered']-before['deadLettered'],failedWrites=after['failedDatabaseWrites']-before['failedDatabaseWrites'],
        errors=run['monitorSummary']['errors'],throttled=int(re.search(r'Backpressure responses \(429\): (\d+)',stdout)[1]),
        httpMs=[float(re.search(label+r': ([0-9.]+)',http)[1]) for label in ('Median','p95','p99')],
        writeMs=latency(a['transactionLatency'],b['transactionLatency']),writeBehindMs=latency(a['persistenceLag'],b['persistenceLag']),
        consumerLagMeanMs=lag_mean,consumerLagEndCumulativeP95=after['consumerLagP95Ms'],
        ready=max(values('ready')),unacked=max(values('unacked')),pending=max(values('pendingDatabase')),
        qps=median(values('dbQps')),hit=100*median(values('bufferHitRatio')),locks=max(values('maxCurrentLockWaitMs')),
        poolActive=max(values('poolActive')),poolWaiting=max(values('poolWaiting')),
        activeConnections=max(s['database']['locks'][0]['active_connections'] for s in samples),hosts=hosts,
        diskMin=min(s['diskFreeBytes'] for s in resources)/2**30,diskLast=resources[-1]['diskFreeBytes']/2**30,
        sampleCount=len(samples),hostSamples=len(resources),maxGap=max(y['timestamp']-x['timestamp'] for x,y in zip(resources,resources[1:])),
        quarterRps=[db_rate(start+duration*i/4,start+duration*(i+1)/4) for i in range(4)],
        fiveMinRps=[db_rate(start+i*300,start+(i+1)*300) for i in range(int(duration//300))],
        target=run['targetAttemptRps'],queryLatencyMs=metrics['queryLatencyMs'])
    if duration >= 1800:
        notes['first30Rps']=db_rate(start,start+1800)
    ready=[((s['timestamp']-start)/60,s['consumer']['queueReady']) for s in samples]
    return notes,ready,mem_traces


def collect():
    results,queues,memory=[],[],[]
    for mode in MODES:
        manifests=sorted(FORMAL.glob(f'{mode}-*/{mode}-*/run.json'))
        manifest=next(p for p in reversed(manifests) if read(p).get('passed'))
        measurements,q,m=analyze(manifest.parent)
        results.append(measurements);queues.append(q);memory.append(m)
    return results,queues,memory


if __name__=='__main__':
    data,_,_=collect()
    (ROOT/'load-tests/results/ec2-formal/measurements.json').write_text(json.dumps(data,indent=2)+'\n')
