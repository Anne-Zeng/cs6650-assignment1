"""Guide a formal run against the current Oregon dual-ingest deployment from this Mac."""
import argparse
import datetime as dt
import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys
import time
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'results/a3-ec2/formal'
ALB = 'http://skitrak-alb-1400622109.us-west-2.elb.amazonaws.com'
CONSUMER = 'http://127.0.0.1:19281'
NODES = ['http://127.0.0.1:19280', 'http://127.0.0.1:19282']
SSH = ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=6',
       '-o', 'StrictHostKeyChecking=yes', '-o', 'HostKeyAlias=54.191.190.202',
       '-i', str(ROOT / 'cs6650-lab1-key.pem'), 'ec2-user@44.245.163.144']
DOCKER_SAMPLE = """
import json, shutil, subprocess, sys, time
while True:
    raw = subprocess.check_output(['sudo', '-n', 'docker', 'stats', '--no-stream',
        '--format', '{{json .}}', 'skitrak-a3-postgres-1', 'skitrak-dist-a3-consumer'], text=True, timeout=15)
    rows = [json.loads(line) for line in raw.splitlines()]
    if {r['Name'] for r in rows} != {'skitrak-a3-postgres-1', 'skitrak-dist-a3-consumer'}:
        raise RuntimeError('A3 resource sample is incomplete')
    print(json.dumps({'timestamp':time.time(), 'diskFreeBytes':shutil.disk_usage('/').free,
                      'containers':rows}), flush=True)
    if sys.argv[1] == 'once': break
    time.sleep(3)
"""
CHROME_ENV = dict(os.environ)
CHROME_ENV.setdefault('CHROME_BIN', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome')
CHROME_ENV.setdefault('NODE_PATH', '/Applications/Codex.app/Contents/Resources/cua_node/lib/node_modules')


def request(url):
    with urlopen(url, timeout=15) as r:
        return json.load(r)


def docker_command(mode):
    return SSH + ["python3 - " + mode + " <<'PYREMOTE'\n" + DOCKER_SAMPLE + "\nPYREMOTE"]


def check():
    for idx, node in enumerate(NODES, 1):
        health = request(node + '/health')
        if health['serverId'] != f'ingest-a3-{idx}' or health['status'] != 'UP':
            raise RuntimeError(f'Unexpected service at {node}')
    if not request(CONSUMER + '/drain')['drained']:
        raise RuntimeError('Consumer has outstanding work; wait for drain')
    metrics = request(ALB + '/analytics/metrics')
    print('ALB → A3, persisted events:', metrics['persistedEvents']['count'],
          '| last report refresh:', metrics['yesterdayByResort']['lastUpdatedAt'], flush=True)
    with urlopen('http://127.0.0.1:15673/', timeout=5) as r:
        if b'RabbitMQ Management' not in r.read(16000):
            raise RuntimeError('Unexpected RabbitMQ page on port 15673')
    sample = json.loads(subprocess.check_output(docker_command('once'), text=True))
    print('Consumer EC2 free disk: %.2f GiB' % (sample['diskFreeBytes'] / 2**30), flush=True)
    subprocess.run(['node', '-e', "require('playwright')"], env=CHROME_ENV, check=True)
    if not Path(CHROME_ENV['CHROME_BIN']).is_file():
        raise RuntimeError('Chrome executable missing')


def endurance_reference():
    candidates = []
    for mode in ('baseline', 'stress'):
        for manifest in sorted(OUT.glob(f'{mode}-*/{mode}-*/run.json'), reverse=True):
            run = json.loads(manifest.read_text())
            if run.get('passed') and run.get('base_url') == ALB and set(run.get('confirmedPerNode', {})) == {'ingest-a3-1', 'ingest-a3-2'}:
                timing = json.loads((manifest.parent/'results/ingest-timing.json').read_text())
                candidates.append((timing['dbCompletedPerSecond'], run['threads'], manifest))
                break
        else:
            raise RuntimeError(f'Endurance needs a passed formal {mode} run')
    return max(candidates)


def run(mode):
    threads = 512 if mode == 'stress' else 128
    extra = []
    reference = None
    if mode == 'endurance':
        rate, threads, reference = endurance_reference()
        print(f'Endurance target: {0.8 * rate:.2f}/s for 1800 s, from {reference}', flush=True)
        extra = ['--max-throughput', str(rate), '--duration', '1800']
    stamp = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%S.%fZ')
    dest = OUT / f'{mode}-{stamp}'
    dest.mkdir()
    if reference:
        (dest/'endurance-reference.txt').write_text(str(reference.relative_to(ROOT))+'\n')
    print('Evidence directory:', dest, flush=True)
    print('While sending, capture RabbitMQ Overview with virtual host skitrak-a3 selected.', flush=True)
    resource_file = dest/'ec2-resources.jsonl'
    cmd = [sys.executable, str(ROOT/'load-tests/run.py'), '--oregon-alb', '--mode', mode,
           '--threads', str(threads), '--consumer-url', CONSUMER, '--output', str(dest), *extra]
    for node in NODES:
        cmd.extend(['--ingest-node', node])
    with resource_file.open('w') as samples, (dest/'ec2-monitor.log').open('w') as errors:
        monitor = subprocess.Popen(docker_command('loop'), stdout=samples, stderr=errors)
        try:
            deadline = time.monotonic()+25
            while not resource_file.stat().st_size:
                if monitor.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError(f'EC2 sampling failed before load, see {errors.name}')
                time.sleep(.25)
            subprocess.run(cmd, check=True)
        finally:
            early_exit = monitor.poll() is not None
            monitor.terminate()
            try:
                monitor.wait(timeout=8)
            except subprocess.TimeoutExpired:
                monitor.kill()
                monitor.wait()
    manifest, = dest.glob('*/run.json')
    folder = manifest.parent
    subprocess.run(['node', str(ROOT/'monitoring/capture_a3_log.cjs'), str(folder/'client.log'),
                    str(dest/'client-metrics.png')], check=True, env=CHROME_ENV)
    data = json.loads(manifest.read_text())
    before = json.loads((folder/'results/database-before.json').read_text())['persistedEvents']['count']
    after = json.loads((folder/'results/analytics-results.json').read_text())['persistedEvents']['count']
    print('Unique DB rows:', before, '->', after, '| added:', after-before)
    print('Node confirmations:', data['confirmedPerNode'], '| monitoring errors:', data['monitorSummary']['errors'])
    print('Client screenshot:', dest/'client-metrics.png', flush=True)
    if early_exit:
        raise RuntimeError('Host resource sampling ended early; check ec2-monitor.log before reporting')
    return dest


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['check', 'baseline', 'stress', 'endurance'])
    args = parser.parse_args()
    os.chdir(ROOT)
    OUT.mkdir(parents=True, exist_ok=True)
    with (OUT/'.run.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit('Another formal run is active. Wait for it to finish.')
        check()
        if args.mode != 'check':
            run(args.mode)
