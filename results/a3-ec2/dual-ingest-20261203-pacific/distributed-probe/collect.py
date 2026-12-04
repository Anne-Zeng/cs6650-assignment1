#!/usr/bin/env python3
"""Bounded local A3 monitoring; raw errors stay errors, never fake zero samples."""
import argparse,csv,datetime,json,shutil,signal,subprocess,time
from pathlib import Path
from urllib.request import urlopen
from urllib.parse import urlparse

def get(url):
    with urlopen(url,timeout=12) as r:return json.load(r)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--consumer-url',default='http://127.0.0.1:18281');p.add_argument('--duration',type=float,default=300)
    p.add_argument('--interval',type=float,default=1);p.add_argument('--output',required=True);p.add_argument('--docker',action='store_true')
    a=p.parse_args()
    if a.duration<=0 or a.interval<.1:p.error('positive duration and interval>=0.1 required')
    if urlparse(a.consumer_url).hostname not in ('localhost','127.0.0.1','::1'):p.error('This collector targets local A3 only')
    folder=Path(a.output);folder.mkdir(parents=True,exist_ok=False);stop=False
    def finish(*_):
        nonlocal stop
        stop=True
    signal.signal(signal.SIGTERM,finish);signal.signal(signal.SIGINT,finish)
    deadline=time.monotonic()+a.duration;previous=None;samples=errors=0
    with (folder/'samples.jsonl').open('w') as raw,(folder/'metrics.csv').open('w',newline='') as f:
        fields=['timestamp','ready','unacked','pendingDatabase','pendingOutbox','oldestPendingMs','poolActive','poolWaiting','dbQps','bufferHitRatio','maxCurrentLockWaitMs','databaseBytes','error']
        writer=csv.DictWriter(f,fieldnames=fields);writer.writeheader()
        while not stop and time.monotonic()<deadline:
            now=time.time();sample={'timestamp':now,'hostFreeBytes':shutil.disk_usage(folder).free};row={'timestamp':now}
            try:
                m=get(a.consumer_url+'/metrics');d=get(a.consumer_url+'/database/metrics');sample.update(consumer=m,database=d)
                stats=d['database'][0];calls=d['statements'][0]['calls'] or 0
                qps=ratio=None
                if previous:
                    elapsed=now-previous[0];delta=calls-previous[1];hits=stats['blks_hit']-previous[2];reads=stats['blks_read']-previous[3]
                    qps=delta/elapsed if elapsed>0 and delta>=0 else None
                    ratio=hits/(hits+reads) if hits+reads>0 and min(hits,reads)>=0 else None
                previous=(now,calls,stats['blks_hit'],stats['blks_read'])
                row.update(ready=m['queueReady'],unacked=m['inFlight'],pendingDatabase=m['pendingDatabaseWrites'],pendingOutbox=m['pendingOutbox'],oldestPendingMs=m['oldestPendingDatabaseMs'],poolActive=d['pool']['active'],poolWaiting=d['pool']['waiting'],dbQps=qps,bufferHitRatio=ratio,maxCurrentLockWaitMs=d['locks'][0]['current_max_lock_wait_ms'],databaseBytes=stats['database_bytes'])
                if a.docker:
                    r=subprocess.run(['docker','stats','--no-stream','--format','{{json .}}','skitrak-a3-postgres-1','skitrak-dist-a3-consumer'],text=True,capture_output=True,timeout=10,check=True)
                    sample['docker']=[json.loads(line) for line in r.stdout.splitlines()]
            except Exception as e:
                sample['error']=type(e).__name__;row['error']=type(e).__name__;errors+=1
            raw.write(json.dumps(sample)+'\n');raw.flush();writer.writerow(row);f.flush();samples+=1
            end=min(deadline,time.monotonic()+a.interval)
            while not stop and time.monotonic()<end:time.sleep(min(.1,max(0,end-time.monotonic())))
    (folder/'summary.json').write_text(json.dumps({'samples':samples,'errors':errors,'notes':['QPS and buffer hits use interval deltas; monitor queries contribute to QPS.','Docker CPU/memory/block I/O describe local containers; CPU may exceed100% across cores.','Sampled queue maxima can miss spikes. Lock wait is current sampled wait duration, not all completed wait times.']},indent=2)+'\n')
    if errors:raise SystemExit(1)
if __name__=='__main__':main()
