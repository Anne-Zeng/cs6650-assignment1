#!/usr/bin/env python3
"""Local real-broker regression: confirmed quarantine and shared bounds at 1/2/4 ingress nodes.
Uses only skitrak-fixes containers on ports181xx. No AWS actions or volume deletion.
Build Maven artifacts first; use an env file with local broker credentials.
"""
import argparse, base64, collections, concurrent.futures, json, os, subprocess, time, uuid
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError
from verify_pipeline import WebSocket, load_lifts

ROOT = Path(__file__).resolve().parents[1]


def wait(action, seconds=90):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        try:
            value=action()
            if value:return value
        except (OSError,ValueError):pass
        time.sleep(.1)
    raise AssertionError('Timed out waiting for test service/state')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--env-file',required=True)
    parser.add_argument('--output',default='results/a2-grading-fixes/integration.json')
    parser.add_argument('--day-base',type=int,default=320,help='Unused day range: base-1,base+1,base+2,base+4')
    args=parser.parse_args()
    if not 2<=args.day_base<=362:parser.error('day-base must be2..362')
    env=os.environ.copy()
    for line in Path(args.env_file).read_text().splitlines():
        if line and not line.startswith('#') and '=' in line:
            k,v=line.split('=',1);env[k]=v
    env.update(BACKPRESSURE_ENABLED='true',BACKPRESSURE_HIGH_WATERMARK='32',
               BACKPRESSURE_LOW_WATERMARK='16',BACKPRESSURE_MAX_WAIT_MS='0',PREFETCH_COUNT='32',ACK_BATCH_SIZE='16')
    compose=['docker','compose','-p','skitrak-fixes','--env-file',str(Path(args.env_file).resolve()),
             '-f',str(ROOT/'deployment/compose.yaml'),'-f',str(ROOT/'deployment/compose.test.yaml')]
    def control(*arguments):subprocess.run(compose+list(arguments),env=env,check=True,stdout=subprocess.DEVNULL,timeout=180)
    auth=base64.b64encode((env.get('RABBITMQ_USER','skitrak')+':'+env['RABBITMQ_PASSWORD']).encode()).decode()
    def request(url,body=None,headers=None):
        req=Request(url,data=None if body is None else json.dumps(body).encode(),
                    headers={'Content-Type':'application/json',**(headers or {})})
        try:
            with urlopen(req,timeout=15) as response:return response.status,json.load(response)
        except HTTPError as error:return error.code,json.loads(error.read())
    def get(path):
        status,value=request('http://127.0.0.1:18181'+path)
        if status!=200:raise OSError('Consumer HTTP '+str(status))
        return value
    def broker(path,body=None):
        status,value=request('http://127.0.0.1:18172/api/'+path,body,{'Authorization':'Basic '+auth})
        if not 200<=status<300:raise OSError('Management HTTP '+str(status))
        return value
    def depths():
        return sum(int(q.get('messages_ready',0)) for q in broker('queues/%2F') if q['name'] in {'resort.'+str(i) for i in range(1,11)})
    urls=['http://127.0.0.1:'+str(p) for p in [18180,18182,18183,18184]]
    result={'localOnly':True,'passed':False,'cases':[]}
    output=ROOT/args.output;output.parent.mkdir(parents=True,exist_ok=True)
    sockets=[]
    try:
        control('up','-d','rabbitmq')
        subprocess.run(['docker','exec','skitrak-fixes-rabbitmq-1','rabbitmqctl','await_startup'],check=True,stdout=subprocess.DEVNULL,timeout=60)
        subprocess.run(['python3',str(ROOT/'deployment/apply-backpressure-policy.py'),'--container','skitrak-fixes-rabbitmq-1'],check=True,stdout=subprocess.DEVNULL)
        control('up','--build','-d')
        for url in urls:wait(lambda url=url:request(url+'/health')[0]==200)
        wait(lambda:get('/health')['healthy'])
        lifts=load_lifts(ROOT/'deployment/config/lift_vertical.json')
        for nodes in [1,2,4]:
            day=args.day_base+nodes
            for resort in range(1,11):
                assert get(f'/leaderboards/{resort}?dayID={day}')['processed']==0,'Choose a fresh test volume or unused day'
            events=[];expected=collections.defaultdict(lambda:collections.defaultdict(int))
            for i in range(1200):
                resort=i%10+1;skier=str(i%31+1);lift=i%40+1
                events.append((str(uuid.uuid4()),resort,skier,lift))
                expected[resort][skier]+=lifts[lift]
            def send(pair):
                i,event=pair;identity,resort,skier,lift=event
                return request(urls[i%nodes]+f'/skiers/{resort}/seasons/2026/days/{day}/skiers/{skier}',
                               {'time':217,'liftID':lift},{'Idempotency-Key':identity})[0]
            control('stop','consumer')
            with concurrent.futures.ThreadPoolExecutor(max_workers=128) as pool:codes=list(pool.map(send,enumerate(events)))
            assert set(codes)<={201,429},collections.Counter(codes)
            # Passive declarations give immediate counts; Management stats alone are sampled.
            measured=subprocess.check_output(['docker','exec','skitrak-fixes-rabbitmq-1','rabbitmqctl','-q',
                'list_queues','name','messages_ready','messages_unacknowledged','--formatter=json'],text=True)
            queues=[q for q in json.loads(measured) if q['name'] in {'resort.'+str(i) for i in range(1,11)}]
            ready=sum(int(q['messages_ready']) for q in queues)
            assert ready<=640 and max(int(q['messages_ready']) for q in queues)<=64
            assert 429 in codes,'Overload must reach the sender as backpressure'
            control('start','consumer');wait(lambda:get('/health')['healthy'])
            def retry(pair):
                until=time.monotonic()+90
                while time.monotonic()<until:
                    code=send(pair)
                    if code==201:return
                    assert code in [429,503],code
                    time.sleep(.25)
                raise AssertionError('Retry deadline')
            with concurrent.futures.ThreadPoolExecutor(max_workers=32) as pool:list(pool.map(retry,enumerate(events)))
            for resort in range(1,11):
                snap=wait(lambda resort=resort:(lambda s:s if s['processed']==120 else None)(get(f'/leaderboards/{resort}?dayID={day}')))
                target=[{'rank':i,'skierID':skier,'vertical':score} for i,(skier,score) in enumerate(
                    sorted(expected[resort].items(),key=lambda item:(-item[1],int(item[0])))[:20],1)]
                assert snap['top']==target
            wait(lambda:get('/drain').get('drained'))
            result['cases'].append({'ingestNodes':nodes,'events':1200,'initialResponses':dict(collections.Counter(codes)),
                                    'readyWithConsumerStopped':ready,'allUniqueEventsAndTop20Verified':True})
            print('PASS overload/retry/dedupe:',nodes,'ingest nodes',flush=True)
        # A real malformed message must reach the actual durable quarantine queue.
        message_id='bad-'+str(uuid.uuid4())
        assert broker('exchanges/%2F/skitrak.exchange/publish',{'routing_key':'resort.3','payload':'{bad json',
                      'payload_encoding':'string','properties':{'delivery_mode':2,'message_id':message_id}})['routed']
        def parked():
            rows=broker('queues/%2F/resort.3.dead/get',{'count':10,'ackmode':'ack_requeue_true','encoding':'auto'})
            return next((row for row in rows if row['properties'].get('message_id')==message_id),None)
        copy=wait(parked);assert copy['payload']=='{bad json'
        assert copy['properties']['delivery_mode']==2 and 'quarantine-reason' in copy['properties']['headers']
        result['durableQuarantineVerified']=True
        # A later valid event for the poisoned resort must still flow to both WS nodes.
        day=args.day_base-1
        for url in urls[:2]:
            ws=WebSocket(url.replace('http:','ws:')+f'/leaderboard/3?dayID={day}')
            ws.wait(lambda s:s['version']==0);sockets.append(ws)
        identity=str(uuid.uuid4())
        assert request(urls[0]+f'/skiers/3/seasons/2026/days/{day}/skiers/7',{'time':217,'liftID':1},{'Idempotency-Key':identity})[0]==201
        for ws in sockets:assert ws.wait(lambda s:s['version']==1)['top'][0]['vertical']==lifts[1]
        result['postQuarantineCrossNodeWebSocketVerified']=True;result['passed']=True
    finally:
        for ws in sockets:ws.close()
        control('start','rabbitmq','consumer')
        output.write_text(json.dumps(result,indent=2)+'\n')
    print('PASS real broker grading-fix integration:',output)


if __name__=='__main__':main()
