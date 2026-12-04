#!/usr/bin/env python3
"""Real local A3 HTTP/WS + PostgreSQL outage/restart + DB poison quarantine regression.
Controls ONLY the skitrak-a3 consumer/postgres containers; keeps all volumes.
"""
import argparse,base64,json,subprocess,sys,time,uuid
from pathlib import Path
from urllib.error import HTTPError,URLError
from urllib.request import Request,urlopen
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'monitoring'))
from collect_a3 import get
from verify_pipeline import http_json
C='http://127.0.0.1:18281';I=['http://127.0.0.1:18280','http://127.0.0.1:18282']

def docker(*args):return subprocess.run(['docker',*args],check=True,capture_output=True,text=True).stdout

def wait(check,seconds=90):
    until=time.monotonic()+seconds;last=None
    while time.monotonic()<until:
        try:
            result=check()
            if result:return result
        except (HTTPError,URLError,ConnectionError,TimeoutError) as e:last=type(e).__name__
        time.sleep(.2)
    raise AssertionError('Timed out waiting for local A3 state: '+str(last))

def post(event,day):
    for attempt in range(100):
        try:return http_json(I[attempt%2]+f"/skiers/{event['resort']}/seasons/2026/days/{day}/skiers/{event['skier']}",{'liftID':event['lift'],'time':event['time']},{'Idempotency-Key':event['id']})
        except HTTPError as e:
            if e.code not in (429,503):raise
            time.sleep(.1)
    raise AssertionError('Could not admit test event')

def event(skier,lift=1):return {'id':str(uuid.uuid4()),'resort':1,'skier':skier,'lift':lift,'time':17}

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--day',type=int,default=270);p.add_argument('--output',default='results/a3-local/integration.json');a=p.parse_args()
    if not 2<=a.day<=365:p.error('day must be2..365; uses this day and the following day')
    out=ROOT/a.output;out.parent.mkdir(parents=True,exist_ok=True);result={'localOnly':True,'day':a.day};trigger=None
    if not get(C+'/drain').get('drained'):raise RuntimeError('Drain existing work first')
    if any(get(C+f'/leaderboards/{r}?dayID={a.day+1}')['processed'] for r in (1,2)):raise RuntimeError('Choose unused fixture days')
    command=[sys.executable,str(ROOT/'monitoring/verify_pipeline.py'),'--ingest-url',I[0],'--ingest-url',I[1],'--consumer-url',C,'--lift-file',str(ROOT/'deployment/config/lift_vertical.json'),'--day',str(a.day),'--output',str(out.with_name('pipeline.json'))]
    subprocess.run(command,check=True,stdout=subprocess.DEVNULL);wait(lambda:get(C+'/drain').get('drained'))
    result['crossNodeWebSocketAndDuplicateCheck']=True;day=a.day+1;skier=1900000000+a.day
    original=[event(skier,1 if i%2==0 else 2) for i in range(10)]
    try:
        docker('stop','skitrak-a3-postgres-1')
        for e in original:post(e,day)
        wait(lambda:get(C+'/metrics')['pendingDatabaseWrites']>=10)
        wait(lambda:get(C+'/metrics')['inFlight']==0)
        try:get(I[0]+f'/skiers/{skier}/stats');raise AssertionError('Stats hid database outage')
        except HTTPError as e:assert e.code==503
        docker('restart','skitrak-a3-consumer-1')
        wait(lambda:get(C+'/health')['healthy'])
        assert get(C+'/metrics')['pendingDatabaseWrites']>=10
        assert get(C+f'/leaderboards/1?dayID={day}')['processed']==10
        for e in original:post(e,day)
        extra=[event(skier) for _ in range(5)]
        for e in extra:post(e,day)
        docker('start','skitrak-a3-postgres-1')
        wait(lambda:get(C+'/drain').get('drained'),120)
        stats=wait(lambda:get(I[1]+f'/skiers/{skier}/stats?dayID={day}&resortID=1'))
        assert stats['totals']=={'runs':15,'vertical':5*167+5*74+5*167},stats
        assert stats['favoriteLift'][0]['lift_id']==1
        result['outage503']=True;result['journalSurvivesConsumerRestart']=True;result['replayExactlyOnce']=True;result['recoveredStats']=stats
        # Force an actual DB-only failure in this fixture's skier, then remove the test trigger.
        poisoned=skier+1000;name='a3_test_'+uuid.uuid4().hex;trigger=name
        sql=f"CREATE FUNCTION {name}() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.skier_id={poisoned} THEN RAISE EXCEPTION 'fixture rejection' USING ERRCODE='23514'; END IF; RETURN NEW; END $$; CREATE TRIGGER {name} BEFORE INSERT ON swipe_events FOR EACH ROW EXECUTE FUNCTION {name}();"
        docker('exec','skitrak-a3-postgres-1','psql','-U','skitrak','-d','skitrak','-v','ON_ERROR_STOP=1','-c',sql)
        failed_before=get(C+'/metrics')['failedDatabaseWrites'];bad=event(poisoned)
        for e in [event(skier),bad,event(skier)]:post(e,day)
        wait(lambda:get(C+'/metrics')['failedDatabaseWrites']==failed_before+1)
        wait(lambda:get(C+'/drain').get('drained'))
        values=dict(line.split('=',1) for line in (ROOT/'deployment/.env.a3').read_text().splitlines() if '=' in line and not line.startswith('#'))
        auth=base64.b64encode(('skitrak:'+values['A3_RABBIT_PASSWORD']).encode()).decode()
        request=Request('http://127.0.0.1:18272/api/queues/%2F/resort.1.dead/get',data=json.dumps({'count':20,'ackmode':'ack_requeue_true','encoding':'auto'}).encode(),headers={'Authorization':'Basic '+auth,'Content-Type':'application/json'})
        with urlopen(request,timeout=10) as r:dead=json.load(r)
        matching=[x for x in dead if x['properties'].get('message_id')==bad['id']]
        assert len(matching)==1 and matching[0]['properties']['delivery_mode']==2,dead
        assert 'database write' in matching[0]['properties']['headers']['quarantine-reason']
        final=wait(lambda:get(I[0]+f'/skiers/{skier}/stats?dayID={day}'))
        assert final['totals']['runs']==17
        assert get(I[0]+f'/skiers/{poisoned}/stats')['totals']['runs']==0
        result['confirmedDatabaseDeadLetter']=True;result['healthyNeighborsPersisted']=True
        result['analytics']=get(I[0]+f'/analytics/metrics?skierID={skier}&dayID={day}');result['databaseMetrics']=get(C+'/database/metrics');result['passed']=True
    finally:
        docker('start','skitrak-a3-postgres-1');docker('start','skitrak-a3-consumer-1')
        if trigger:
            docker('exec','skitrak-a3-postgres-1','psql','-U','skitrak','-d','skitrak','-v','ON_ERROR_STOP=1','-c',f'DROP TRIGGER IF EXISTS {trigger} ON swipe_events; DROP FUNCTION IF EXISTS {trigger}();')
        out.write_text(json.dumps(result,indent=2)+'\n')
    print('A3 local fault/correctness regression passed: '+str(out))
if __name__=='__main__':main()
