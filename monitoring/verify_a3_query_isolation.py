#!/usr/bin/env python3
"""Local-only regression: blocked SQL reads must not block hot leaderboard/health."""
import concurrent.futures,json,subprocess,time
from pathlib import Path
from urllib.request import urlopen
from urllib.error import HTTPError
ROOT=Path(__file__).resolve().parents[1]
BASE='http://127.0.0.1:18281'

def request(path):
    try:
        with urlopen(BASE+path,timeout=12) as r:return r.status,json.load(r)
    except HTTPError as e:return e.code,None

def sql(query):
    return subprocess.run(['docker','exec','skitrak-a3-postgres-1','psql','-U','skitrak','-d','skitrak','-At','-c',query],check=True,capture_output=True,text=True).stdout.strip()

def main():
    ready=time.monotonic()+90
    while time.monotonic()<ready:
        try:
            if request('/drain')[1]['drained']:break
        except Exception:pass
        time.sleep(.5)
    else:raise AssertionError('No drained baseline for query isolation check')
    assert request('/skiers/1/stats')[0]==200,'Warm schema/pool before deliberate lock contention'
    blocker=subprocess.Popen(['docker','exec','skitrak-a3-postgres-1','psql','-U','skitrak','-d','skitrak','-v','ON_ERROR_STOP=1','-c','BEGIN; LOCK TABLE skier_day_stats IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(5); COMMIT;'],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE,text=True)
    try:
        until=time.monotonic()+3
        while time.monotonic()<until:
            if sql("SELECT COUNT(*) FROM pg_locks WHERE relation='skier_day_stats'::regclass AND mode='AccessExclusiveLock' AND granted;")=='1':break
            time.sleep(.05)
        else:raise AssertionError('Test table lock not acquired')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as threads:
            reads=[threads.submit(request,'/skiers/1/stats') for _ in range(2)]
            until=time.monotonic()+2
            while time.monotonic()<until:
                if int(sql("SELECT COUNT(*) FROM pg_stat_activity WHERE application_name='skitrak-a3' AND wait_event_type='Lock';"))>=2:break
                time.sleep(.05)
            else:raise AssertionError('Expected two blocked persisted reads')
            start=time.monotonic();assert request('/health')[0]==200;health_ms=(time.monotonic()-start)*1000
            start=time.monotonic();assert request('/leaderboards/1?dayID=1')[0]==200;hot_ms=(time.monotonic()-start)*1000
            assert request('/skiers/1/stats')[0]==429,'Query capacity should reject, not occupy all HTTP workers'
            assert health_ms<1000 and hot_ms<1000,(health_ms,hot_ms)
            assert all(f.result()[0]==200 for f in reads)
        assert all(request('/skiers/1/stats')[0]==200 for _ in range(5)),'Query permit leaked'
        blocker.wait(timeout=10)
        result={'passed':True,'twoBlockedDatabaseReads':True,'excessQuery429':True,'healthMs':health_ms,'hotSnapshotMs':hot_ms,'releasedPermitsVerified':True,'note':'Local contention regression, not report workload latency SLA evidence.'}
        (ROOT/'results/a3-local/query-isolation.json').write_text(json.dumps(result,indent=2)+'\n')
        print('Local HTTP query isolation passed')
    finally:
        if blocker.poll() is None:blocker.wait(timeout=12)
if __name__=='__main__':main()
