#!/usr/bin/env python3
"""Local A3 baseline/stress/endurance; preserves each run, never deploys AWS."""
import argparse,datetime,hashlib,json,math,os,subprocess,sys,time
from pathlib import Path
from urllib.parse import urlparse
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'monitoring'))
from collect_a3 import get
ROOT=Path(__file__).resolve().parents[1]

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--mode',choices=['smoke','tuning','baseline','stress','endurance'],default='smoke')
    p.add_argument('--base-url',default='http://127.0.0.1:18280');p.add_argument('--consumer-url',default='http://127.0.0.1:18281')
    p.add_argument('--oregon-alb',action='store_true',help='Send load to the existing course ALB in Oregon; use loopback tunnels for monitoring')
    p.add_argument('--threads',type=int);p.add_argument('--max-throughput',type=float,help='Measured sustained DB-completed events/s, not HTTP acceptance')
    p.add_argument('--duration',type=int,default=1800);p.add_argument('--java',default='java');p.add_argument('--output',default='load-tests/results')
    p.add_argument('--docker',action='store_true',help='Collect local container CPU/memory/I/O')
    p.add_argument('--ingest-node',action='append',default=[],
                   help='Direct local ingest URL for per-node accepted-request accounting (repeatable)')
    a=p.parse_args()
    if a.threads is None:a.threads=512 if a.mode=='stress' else 128
    if any(urlparse(u).hostname not in ('localhost','127.0.0.1','::1') for u in [a.base_url,a.consumer_url,*a.ingest_node]):p.error('Use loopback endpoints, or select --oregon-alb for the course load balancer')
    if a.oregon_alb:
        a.base_url='http://skitrak-alb-1400622109.us-west-2.elb.amazonaws.com'
    if a.threads<1 or a.duration<1:p.error('positive threads/duration required')
    target=0
    if a.mode=='endurance':
        if not a.max_throughput or not math.isfinite(a.max_throughput) or a.max_throughput<=0:p.error('endurance requires --max-throughput from a completed measurement')
        target=.8*a.max_throughput
    # N starts span N-1 intervals. Cover the entire requested duration.
    events={'smoke':10000,'tuning':50000,'baseline':500000,'stress':1000000,'endurance':max(32,math.ceil(target*a.duration)+1)}[a.mode]
    stamp=datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S.%fZ');out=ROOT/a.output/(a.mode+'-'+stamp);out.mkdir(parents=True,exist_ok=False)
    before=None;ready_deadline=time.monotonic()+90
    while time.monotonic()<ready_deadline:
        try:
            before=get(a.consumer_url+'/drain')
            if before.get('drained'):break
        except Exception:pass
        time.sleep(.5)
    else:raise RuntimeError('No healthy drained baseline within90s; stop other producers and inspect pending DB/outbox/queue state')
    (out/'consumer-before.json').write_text(json.dumps(before,indent=2))
    manifest=vars(a)|{'events':events,'targetAttemptRps':target,'startUTC':datetime.datetime.now(datetime.timezone.utc).isoformat(),'actualWriteBehind':before.get('writeBehind'),'enduranceNote':'Pacing includes retries. Actual successful rate and duration must be measured; no guarantee of exactly80% load.'}
    env=os.environ.copy();env['A3_MODE']='true';env['CLIENT_TARGET_RPS']=str(target)
    warmup={'smoke':10,'tuning':100}.get(a.mode,min(1000,max(1,events//32)))
    jvm_options = ['-Dskitrak.compressAttempts=true'] if events >= 500000 else []
    if target:
        jvm_options.extend(['-Dskitrak.generateOnDemand=true', f'-Dskitrak.phaseTimeoutSeconds={a.duration+600}'])
    elif a.mode=='stress':
        jvm_options.append('-Dskitrak.phaseTimeoutSeconds=3600')
    client_jar=ROOT/'client-v2/target/client-v2.jar'
    manifest['clientJarSha256']=hashlib.sha256(client_jar.read_bytes()).hexdigest()
    cmd=[a.java,*jvm_options,'-jar',str(client_jar),a.base_url,str(events),str(a.threads),str(warmup),'10','buffered','6650',a.consumer_url,'600']
    manifest['command']=cmd;monitor=None;client=None
    with (out/'monitor.log').open('w') as mon,(out/'client.log').open('w') as log:
        try:
            monitor_cmd=[sys.executable,str(ROOT/'monitoring/collect_a3.py'),'--consumer-url',a.consumer_url,'--duration',str(max(7200,a.duration+1200)),'--interval','1','--output',str(out/'monitor')]
            if a.docker:monitor_cmd.append('--docker')
            monitor=subprocess.Popen(monitor_cmd,stdout=mon,stderr=subprocess.STDOUT)
            ready=time.monotonic()+30
            while time.monotonic()<ready:
                raw=out/'monitor/samples.jsonl'
                if monitor.poll() is not None:raise RuntimeError('Monitor failed before load')
                if raw.exists() and raw.read_text().strip():
                    initial=json.loads(raw.read_text().splitlines()[-1])
                    if 'error' in initial:raise RuntimeError('Monitor baseline failed: '+initial['error'])
                    break
                time.sleep(.2)
            else:raise RuntimeError('No monitoring baseline')
            nodes=a.ingest_node or [a.base_url]
            def read_nodes():
                responses=[get(url.rstrip('/')+'/metrics') for url in nodes]
                by_id={node['serverId']:node for node in responses}
                if len(by_id)!=len(nodes):raise RuntimeError('Repeated ingest server IDs')
                return by_id
            manifest['ingestBefore']=read_nodes()
            manifest['clientStartUTC']=datetime.datetime.now(datetime.timezone.utc).isoformat()
            client=subprocess.Popen(cmd,cwd=out,env=env,stdout=log,stderr=subprocess.STDOUT)
            while client.poll() is None:
                if monitor.poll() is not None:raise RuntimeError('Monitor exited during load')
                time.sleep(.5)
            manifest['clientEndUTC']=datetime.datetime.now(datetime.timezone.utc).isoformat();manifest['exitCode']=client.returncode
            manifest['consumerAfter']=get(a.consumer_url+'/drain')
            manifest['ingestAfter']=read_nodes()
            if client.returncode or not manifest['consumerAfter'].get('drained'):raise RuntimeError('Load failed; evidence retained')
            if target:
                timing=json.loads((out/'results/ingest-timing.json').read_text())
                if timing['sendingSeconds'] < a.duration:
                    raise RuntimeError('Paced sending ended before the requested endurance duration')
            for counter in ('deadLettered','failedDatabaseWrites'):
                if manifest['consumerAfter'][counter]!=before[counter]:raise RuntimeError(f'{counter} changed during load')
            if a.ingest_node:
                accepted={node:m['publishesConfirmed']-manifest['ingestBefore'][node]['publishesConfirmed']
                          for node,m in manifest['ingestAfter'].items()}
                manifest['confirmedPerNode']=accepted
                # A lost HTTP response can cause another confirmed publish for
                # the same UUID. The client checks unique persisted rows separately.
                if sum(accepted.values())<events or min(accepted.values())<=0:
                    raise RuntimeError(f'Ingest node confirmation counts do not reconcile: {accepted}')
            manifest['passed']=True
        except BaseException as e:manifest['failure']=type(e).__name__+': '+str(e);raise
        finally:
            if client is not None and client.poll() is None:client.terminate();client.wait(timeout=20)
            if monitor is not None:
                monitor.terminate()
                try:monitor.wait(timeout=20)
                except subprocess.TimeoutExpired:monitor.kill();monitor.wait()
            if a.docker:
                r=subprocess.run(['docker','logs','--since',manifest['startUTC'],'skitrak-a3-postgres-1'],capture_output=True,text=True)
                (out/'postgres.log').write_text(r.stdout+r.stderr)
            summary=out/'monitor/summary.json'
            manifest['monitorSummary']=json.loads(summary.read_text()) if summary.exists() else {'error':'Missing monitoring summary'}
            if manifest['monitorSummary'].get('errors')!=0:
                manifest['passed']=False;manifest.setdefault('failure','Monitoring did not finish with zero errors')
            (out/'run.json').write_text(json.dumps(manifest,indent=2)+'\n')
    if not manifest.get('passed'):raise RuntimeError(manifest.get('failure','Run failed'))
    print('Passed; evidence: '+str(out))
if __name__=='__main__':main()
