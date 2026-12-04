#!/usr/bin/env python3
"""Five local write-behind configurations, preserving volumes and restoring initial tuning."""
import argparse,json,os,subprocess,sys,time
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'monitoring'))
from collect_a3 import get

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--mode',choices=['smoke','tuning','baseline'],default='smoke');p.add_argument('--java',default='java');a=p.parse_args()
    url='http://127.0.0.1:18281';before=get(url+'/drain')
    if not before.get('drained'):raise RuntimeError('Drain before changing batch configuration')
    initial=before['writeBehind'];configs=json.loads((ROOT/'load-tests/configs/batches.json').read_text())
    initial_limit=before['journalLimitPerResort']
    sweep_limit=max(initial_limit,2*max(c['batchSize'] for c in configs))
    def configure(size,flush,limit):
        if not get(url+'/drain').get('drained'):raise RuntimeError('Refusing to restart with pending work')
        env=os.environ.copy();env.update(DB_BATCH_SIZE=str(size),DB_FLUSH_MS=str(flush),JOURNAL_MAX_PENDING_PER_RESORT=str(limit))
        subprocess.run(['docker','compose','--env-file','deployment/.env.a3','-f','deployment/compose.a3.yaml','up','-d','--no-deps','consumer'],cwd=ROOT,env=env,check=True)
        until=time.monotonic()+90
        while time.monotonic()<until:
            try:
                m=get(url+'/drain')
                if (m.get('drained') and m['writeBehind']['batchSize']==size
                        and m['writeBehind']['flushMs']==flush and m['journalLimitPerResort']==limit):return
            except Exception:pass
            time.sleep(.5)
        raise RuntimeError('Consumer did not restore expected batch configuration')
    try:
        for c in configs:
            configure(c['batchSize'],c['flushMs'],sweep_limit)
            subprocess.run([sys.executable,str(ROOT/'load-tests/run.py'),'--mode',a.mode,'--java',a.java,'--docker','--output','load-tests/results/batch-sweep/'+c['name']],cwd=ROOT,check=True)
    finally:
        # If a failed run is still draining, preserve it; do not restart away evidence.
        if get(url+'/drain').get('drained'):configure(initial['batchSize'],initial['flushMs'],initial_limit)
        else:print('Pipeline not drained: configuration retained; inspect before restarting.',file=sys.stderr)
if __name__=='__main__':main()
