#!/usr/bin/env python3
"""Measure local persisted reads against a fixed, populated time window after drain."""
import argparse
import datetime as dt
import json
import math
import time
from pathlib import Path
from urllib.parse import urlencode, urlsplit
from urllib.request import urlopen


def get(url):
    # Give the public proxy time to return its own status and payload.
    with urlopen(url, timeout=30) as response:
        return json.load(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', default='http://127.0.0.1:18280')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--samples', type=int, default=20)
    parser.add_argument('--end-time', type=dt.datetime.fromisoformat, help='Reuse a prior probe window (ISO offset timestamp)')
    args = parser.parse_args()
    if urlsplit(args.base_url).hostname not in ('127.0.0.1', 'localhost', '::1') or args.samples < 1:
        parser.error('Use a loopback endpoint and a positive sample count')
    end = args.end_time or dt.datetime.now(dt.timezone.utc)
    if end.utcoffset() is None:
        parser.error('--end-time must include a UTC offset')
    window = {'startTime': (end-dt.timedelta(hours=1)).isoformat(), 'endTime': end.isoformat()}
    samples = []
    for i in range(args.samples):
        skier = 1 + (i * 7919) % 100000
        start = time.perf_counter()
        stats = get(f'{args.base_url}/skiers/{skier}/stats')
        stats_ms = (time.perf_counter() - start) * 1000
        query = urlencode(dict(window, skierID=skier, resortID=1+i%10, dayID=1, n=100))
        start = time.perf_counter()
        metrics = get(f'{args.base_url}/analytics/metrics?{query}')
        elapsed_ms = (time.perf_counter() - start) * 1000
        if len(metrics['leaderboard']) != 100 or not stats['totals']['runs']:
            raise ValueError(f'Unexpected empty or undersized fixture for skier {skier}')
        if (stats['totals'] != metrics['skierTotals'] or stats['favoriteLift'] != metrics['favoriteLift']
                or stats['days'] != metrics['skierStats'] or stats['resorts'] != metrics['visitedResorts']):
            raise ValueError(f'Personal stats disagree across public endpoints for skier {skier}')
        samples.append(dict(statsHttpMs=stats_ms, metricsHttpMs=elapsed_ms,
                            skierID=skier, resortID=1+i%10, **metrics['queryLatencyMs']))
    result = {'samples': samples, 'window': window, 'persistedEvents': metrics['persistedEvents']['count'],
              'distinctSkiers': metrics['activeSkiers'][0]['unique_skiers'], 'latencyMs': {}}
    for key in ('statsHttpMs', 'metricsHttpMs', *metrics['queryLatencyMs']):
        values = sorted(s[key] for s in samples)
        result['latencyMs'][key] = {name: values[math.ceil(q*len(values))-1]
                                     for name, q in [('p50', .5), ('p95', .95), ('p99', .99), ('max', 1)]}
    args.output.write_text(json.dumps(result, indent=2) + '\n')


if __name__ == '__main__':
    main()
