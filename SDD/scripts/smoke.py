#!/usr/bin/env python3
"""Compile and launch five independent JVMs; no Maven or Docker required."""
import concurrent.futures, json, os, pathlib, subprocess, tempfile, time, urllib.request, urllib.error
ROOT=pathlib.Path(__file__).resolve().parents[1]; TOKEN='local-demo-token'

def call(port,path,method='GET',body=None,headers=None):
    h={'X-Admin-Token':TOKEN,**(headers or {})}; req=urllib.request.Request(f'http://127.0.0.1:{port}{path}',data=None if body is None else body.encode(),headers=h,method=method)
    try:
        with urllib.request.urlopen(req,timeout=5) as r:return r.status,json.loads(r.read())
    except urllib.error.HTTPError as e:return e.code,json.loads(e.read())

def eventually(fn,seconds=25):
    until=time.monotonic()+seconds
    while time.monotonic()<until:
        try:
            if fn():return
        except Exception:pass
        time.sleep(.4)
    raise AssertionError('condition did not become true')

def main():
    with tempfile.TemporaryDirectory() as temp:
        temp=pathlib.Path(temp); classes=temp/'classes';classes.mkdir();subprocess.run(['javac','-d',str(classes),*map(str,(ROOT/'src/main/java/dynamo').glob('*.java'))],check=True)
        members=','.join(f'n{i}=http://127.0.0.1:{19080+i}' for i in range(1,6));procs={}
        def start(i):
            env={**os.environ,'NODE_ID':f'n{i}','PORT':str(19080+i),'DATA_DIR':str(temp/f'n{i}'),'MEMBERS':members,'ADMIN_TOKEN':TOKEN,'N':'3','R':'2','W':'2'}
            procs[i]=subprocess.Popen(['java','-cp',str(classes),'dynamo.Node'],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        def stop(i):
            procs[i].kill();procs[i].wait()
        try:
            for i in range(1,6):start(i)
            for i in range(1,6):eventually(lambda:call(19080+i,'/health')[0]==200)
            status,a=call(19081,'/kv/cart','PUT','apple');assert status==200,a
            eventually(lambda:call(19082,'/kv/cart')[1]['versions'][0]['value']=='apple');print('PASS cross-node PUT/GET',flush=True)
            # Concurrent writes using independent coordinators and no causal context.
            with concurrent.futures.ThreadPoolExecutor() as pool:
                results=list(pool.map(lambda i:call(19080+i,'/kv/conflict','PUT',f'v{i}'),[1,2]));assert all(s==200 for s,_ in results)
            eventually(lambda:len(call(19083,'/kv/conflict')[1]['versions'])==2);print('PASS concurrent siblings',flush=True)
            _,read=call(19083,'/kv/conflict');assert call(19083,'/kv/conflict','PUT','merged',{'X-Context':read['context']})[0]==200
            eventually(lambda:[v['value'] for v in call(19084,'/kv/conflict')[1]['versions']]==['merged']);print('PASS causal reconciliation',flush=True)
            _,prefs=call(19081,'/admin/preference?cart');failed=int(prefs[0][1:]);stop(failed);coordinator=next(i for i in range(1,6) if i!=failed)
            assert call(19080+coordinator,'/kv/cart','PUT','pear',{'X-Context':a['context']})[0]==200
            eventually(lambda:any(call(19080+i,'/admin/status')[1]['hints']>0 for i in range(1,6) if i!=failed));print('PASS sloppy quorum and hinted handoff creation',flush=True)
            start(failed);eventually(lambda:call(19080+failed,'/health')[0]==200);eventually(lambda:all(call(19080+i,'/admin/status')[1]['hints']==0 for i in range(1,6)));print('PASS hint delivery after restart',flush=True)
            # Stop four nodes and require W=2.
            for i in range(2,6):stop(i)
            assert call(19081,'/kv/noquorum','PUT','x')[0]==503;print('PASS no false success below W',flush=True)
            for i in range(2,6):start(i)
            for i in range(1,6):eventually(lambda:call(19080+i,'/health')[0]==200)
            eventually(lambda:any(v['value']=='pear' for v in call(19082,'/kv/cart')[1]['versions']));print('PASS restart persistence',flush=True)
        finally:
            for p in procs.values():
                if p.poll() is None:p.kill();p.wait()
if __name__=='__main__':main()
