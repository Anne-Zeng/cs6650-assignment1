#!/usr/bin/env python3
"""Reduce one local A3 run to run-scoped performance and correctness evidence."""
import argparse
import csv
import datetime as dt
import gzip
import json
import math
import re
from pathlib import Path
from statistics import mean, median


def quantile(values, fraction):
    values = sorted(values)
    return values[max(0, math.ceil(fraction * len(values)) - 1)]


def latency(before, after):
    if before['samples'] == 0:
        return [after[k] for k in ('p50Ms', 'p95Ms', 'p99Ms')]
    buckets = after['bucketCountsMs']
    counts = {key: value - before['bucketCountsMs'][key] for key, value in buckets.items()}
    bounds = []
    for q in (.5, .95, .99):
        rank = math.ceil(sum(counts.values()) * q)
        for bound, count in counts.items():
            rank -= count
            if rank <= 0:
                bounds.append(bound if bound.startswith('>') else int(bound))
                break
    return bounds


def byte_count(value):
    number, unit = re.fullmatch(r'([0-9.]+)([a-zA-Z]+)', value.strip()).groups()
    scale = {'B': 1, 'kB': 1000, 'KB': 1000, 'MB': 1e6, 'GB': 1e9, 'TB': 1e12,
             'KiB': 1024, 'MiB': 1024**2, 'GiB': 1024**3, 'TiB': 1024**4}
    return float(number) * scale[unit]


def summarize(folder):
    manifest = json.loads((folder/'run.json').read_text())
    if not manifest.get('passed'):
        raise ValueError(f'Run did not pass: {folder}')
    before = json.loads((folder/'consumer-before.json').read_text())
    after = manifest['consumerAfter']
    a, b = before['writeBehind'], after['writeBehind']
    log = (folder/'client.log').read_text()
    http = log.split('--- HTTP attempt latency ---')[1].split('---')[0]
    ingest = log.split('--- Total ingest ---')[1]
    def number(pattern, source):
        return float(re.search(pattern, source).group(1))
    samples = [json.loads(line) for line in (folder/'monitor/samples.jsonl').open()]
    with (folder/'monitor/metrics.csv').open() as source:
        rows = list(csv.DictReader(source))
    raw = next((folder/'results').glob('swipes-*.csv*'))
    opener = gzip.open if raw.suffix == '.gz' else open
    start, end = math.inf, 0
    with opener(raw, 'rt') as source:
        for row in csv.DictReader(source):
            t0 = dt.datetime.fromisoformat(row['timestamp'].replace('Z', '+00:00')).timestamp()
            t1 = dt.datetime.fromisoformat(row['responseTimestamp'].replace('Z', '+00:00')).timestamp()
            start, end = min(start, t0), max(end, t1)
    selected = [s for s in samples if start <= s['timestamp'] <= end]
    markers = [min(samples, key=lambda s: abs(s['timestamp'] - (start + (end-start)*i/4))) for i in range(5)]
    def rate(x, y):
        delta = y['consumer']['writeBehind']['completedJournalRows'] - x['consumer']['writeBehind']['completedJournalRows']
        return delta / (y['timestamp'] - x['timestamp'])
    def resource(s, role):
        return next(x for x in s['docker'] if x['Name'] == f'skitrak-a3-{role}-1')
    resources = {}
    for role in ('postgres', 'consumer'):
        cpu = [float(resource(s, role)['CPUPerc'].strip('%')) for s in selected]
        mem = [byte_count(resource(s, role)['MemUsage'].split('/')[0])/2**20 for s in selected]
        def io(s):
            return [byte_count(v) for v in resource(s, role)['BlockIO'].split('/')]
        resources[role] = dict(cpuMean=mean(cpu), cpuPeak=max(cpu), memoryMiBFirst=mem[0],
                               memoryMiBLast=mem[-1], memoryMiBPeak=max(mem),
                               blockIoDeltaGB=[(y-x)/1e9 for x,y in zip(io(samples[0]),io(samples[-1]))])
    analytics = json.loads((folder/'results/analytics-results.json').read_text())
    initial_count = json.loads((folder/'results/database-before.json').read_text())['persistedEvents']['count']
    values = lambda key: [float(r[key]) for r in rows if r[key]]
    output = dict(run=str(folder), events=manifest['events'], passed=manifest['passed'], threads=manifest['threads'],
                  targetAttemptRps=manifest['targetAttemptRps'], nodeConfirmations=manifest.get('confirmedPerNode'),
                  firstAttemptEpoch=start, lastResponseEpoch=end, sendingSeconds=number(r'Runtime: ([0-9.]+)', ingest),
                  httpRps=number(r'\nThroughput: ([0-9.]+)', ingest),
                  endToEndRps=number(r'End-to-end throughput: ([0-9.]+)', ingest),
                  drainSeconds=number(r'Pipeline drain and final WebSocket verification: ([0-9.]+)', ingest),
                  attempts=int(number(r'Application request attempts: (\d+)', log)),
                  throttles=int(number(r'Backpressure responses \(429\): (\d+)', log)),
                  httpMs=[number(label+r': ([0-9.]+)',http) for label in ('Median','p95','p99')],
                  writeMs=latency(a['transactionLatency'],b['transactionLatency']),
                  persistenceLagMs=latency(a['persistenceLag'],b['persistenceLag']),
                  batch=b['batchSize'], flush=b['flushMs'], journalLimit=after['journalLimitPerResort'],
                  actualBatch=(b['completedJournalRows']-a['completedJournalRows'])/(b['commits']-a['commits']),
                  dbRowsBefore=initial_count, dbRowsAfter=analytics['persistedEvents']['count'],
                  dbRowDelta=analytics['persistedEvents']['count']-initial_count,
                  journalCompleted=b['completedJournalRows']-a['completedJournalRows'],
                  deltaDeadLetters=after['deadLettered']-before['deadLettered'],
                  deltaFailedWrites=after['failedDatabaseWrites']-before['failedDatabaseWrites'],
                  drained=after['drained'], sampleCount=len(samples), monitorErrors=manifest['monitorSummary']['errors'],
                  queryLatencyMs=analytics['queryLatencyMs'], resources=resources,
                  quarterDbRps=[rate(x,y) for x,y in zip(markers,markers[1:])],
                  dbBytesStart=values('databaseBytes')[0], dbBytesEnd=values('databaseBytes')[-1],
                  dbQpsMedian=median(values('dbQps')), hitRatioMedian=median(values('bufferHitRatio')),
                  peakReady=max(values('ready')), peakUnacked=max(values('unacked')),
                  peakReadyPerResort=max(v['queueReady'] for s in samples for v in s['consumer']['perResort'].values()),
                  peakPending=max(values('pendingDatabase')), maxAgeMs=max(values('oldestPendingMs')),
                  poolWaitPeak=max(values('poolWaiting')), poolActivePeak=max(values('poolActive')),
                  lockWaitMsPeak=max(values('maxCurrentLockWaitMs')),
                  activeConnectionsPeak=max(s['database']['locks'][0]['active_connections'] for s in samples),
                  hostMinFreeGiB=min((s['hostFreeBytes']/2**30 for s in samples if 'hostFreeBytes' in s),default=None))
    if manifest['mode']=='endurance':
        output['firstToLastAttemptWallSeconds'] = end-start
        output['longestSampleIntervalSeconds'] = max(y['timestamp']-x['timestamp'] for x,y in zip(samples,samples[1:]))
        # Use adjacent completed-row samples. Endpoints can differ by one monitor interval.
        bins = []
        for i in range(int((end-start)//300)):
            left, right = [min(samples,key=lambda s:abs(s['timestamp']-t)) for t in
                           (start+300*i, start+300*(i+1))]
            interval = [s for s in selected if left['timestamp']<=s['timestamp']<right['timestamp']]
            bins.append({'minutes':[5*i,5*(i+1)], 'dbRps':rate(left,right),
                         'pendingPeak':max(s['consumer']['pendingDatabaseWrites'] for s in interval),
                         'consumerMedianMiB':median(byte_count(resource(s,'consumer')['MemUsage'].split('/')[0])/2**20
                                                    for s in interval)})
        output['fiveMinuteWindows']=bins
        if end-start >= 1800:
            left, right = [min(samples, key=lambda s:abs(s['timestamp']-t)) for t in (start, start+1800)]
            output['firstThirtyMinutes'] = {
                'sampledSeconds': right['timestamp']-left['timestamp'],
                'completedJournalRows': right['consumer']['writeBehind']['completedJournalRows']
                                        - left['consumer']['writeBehind']['completedJournalRows'],
                'dbRps': rate(left,right)}
    if not (output['dbRowDelta'] == output['journalCompleted'] == output['events']):
        raise ValueError(f'Database reconciliation failed: {folder}')
    return output


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('runs', nargs='+', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    args.output.write_text(json.dumps([summarize(p) for p in args.runs], indent=2)+'\n')
