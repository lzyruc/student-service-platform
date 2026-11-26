"""Register/upload/publish through Java; never inserts policies or vectors directly.
Use POLICY_ADMIN_TOKEN (normal admin login), or --local-maintenance for a short-lived
locally signed admin token using the existing local settings. Tokens are never saved.
"""
from pathlib import Path
import argparse,base64,hashlib,hmac,json,os,time,uuid
import requests
ROOT=Path(__file__).resolve().parents[3]
HERE=Path(__file__).resolve().parent

def admin_headers(local=False):
    token=os.getenv('POLICY_ADMIN_TOKEN')
    if not token and local:
        cfg=json.loads((ROOT/'backend/local-config.json').read_text(encoding='utf-8-sig'))
        enc=lambda data:base64.urlsafe_b64encode(json.dumps(data,separators=(',',':')).encode()).rstrip(b'=').decode()
        # Local maintenance explicitly authorized by the operator; still exercises JWT, role,
        # active admin lookup, file ownership and all normal policy Service validations.
        body=enc({'alg':'HS256','typ':'JWT'})+'.'+enc({'iss':'student-service-platform','sub':cfg.get('ADMIN_BOOTSTRAP_USERNAME','admin'),'role':'admin','iat':int(time.time()),'exp':int(time.time())+3600,'jti':str(uuid.uuid4())})
        token=body+'.'+base64.urlsafe_b64encode(hmac.new(cfg['JWT_SECRET'].encode(),body.encode(),hashlib.sha256).digest()).rstrip(b'=').decode()
    if not token:raise RuntimeError('Set POLICY_ADMIN_TOKEN or opt into --local-maintenance')
    return {'Authorization':'Bearer '+token}

def run(local=False,replace=False,base='http://127.0.0.1:8081',reingest=False):
    headers=admin_headers(local)
    session=requests.Session();session.trust_env=False
    # Wait for the independently started Python service before changing publication states.
    requests_session=session
    requests_session.get("http://127.0.0.1:8000/openapi.json",timeout=10).raise_for_status()
    def call(method,path,**kw):
        r=session.request(method,base+path,headers=headers,timeout=90,**kw)
        if r.status_code>=400:raise RuntimeError(f'policy API HTTP {r.status_code}: {path}')
        data=r.json()
        if data.get('code')!=200:raise RuntimeError('policy API business failure: '+path)
        return data.get('data')
    if reingest:
        imported=json.loads((HERE/'ingestion.json').read_text(encoding='utf-8'))
        for row in imported:
            pid=row['policy_id']
            current=call('GET',f'/api/admin/knowledge/documents/{pid}')
            if current['docStatus']!='PUBLISHED':raise RuntimeError('Only republish an existing published corpus policy: '+pid)
            call('POST',f'/api/admin/knowledge/documents/{pid}/publish')
            deadline=time.monotonic()+300
            while True:
                state=call('GET',f'/api/admin/knowledge/documents/{pid}')
                if state['ingestStatus'] in ['READY','FAILED']:break
                if time.monotonic()>deadline:raise TimeoutError('ingestion timeout')
                time.sleep(.5)
            if state['ingestStatus']!='READY' or state['contentHash']!=row['content_hash'] or state['chunkCount']!=row['chunk_count']:
                raise RuntimeError('Corpus changed or reingestion failed: '+pid)
            print(row['key'],'reingested READY',flush=True)
        return
    existing=call('GET','/api/admin/knowledge/documents',params={'pageSize':100})['records']
    work=ROOT.parent.parent/'tmp'/('policy-import-'+time.strftime('%Y%m%d-%H%M%S'));work.mkdir(parents=True,exist_ok=False)
    (work/'policy-records-before.json').write_text(json.dumps(existing,ensure_ascii=False,indent=2),encoding='utf-8')
    if replace:
        # Preserve SQL records and uploaded files; put prior publications back into DRAFT.
        for row in existing:
            data={k:row.get(k) for k in ['title','category','audience','version','effectiveDate','expiryDate','tags','content','keywords','officialUrl','remark','fileId']}
            call('PUT',f'/api/admin/knowledge/documents/{row["id"]}',json=data)
            r=session.delete(f'http://127.0.0.1:8000/api/admin/ai/documents/{row["id"]}',timeout=30);r.raise_for_status()
    manifest=json.loads((HERE/'materials.json').read_text(encoding='utf-8'))
    imported=[]
    for row in manifest:
        path=ROOT/'文件'/row['filename']
        assert hashlib.sha256(path.read_bytes()).hexdigest()==row['sha256']
        with path.open('rb') as f:
            uploaded=call('POST','/api/file/upload',files={'file':(path.name,f,'application/pdf' if path.suffix.lower()=='.pdf' else 'image/jpeg')},data={'businessType':'policy'})
        data={'title':row['title'],'category':row['category'],'audience':row['audience_code'],'version':row['version'] or 'UNKNOWN','tags':['policy-corpus-v1'],'remark':'文件来源：本地提供；公开来源URL未核实。'+row['audience_description'],'fileId':uploaded['id']}
        created=call('POST','/api/admin/knowledge/documents',json=data);pid=created['id']
        call('POST',f'/api/admin/knowledge/documents/{pid}/publish')
        deadline=time.monotonic()+300
        while True:
            state=call('GET',f'/api/admin/knowledge/documents/{pid}')
            if state['ingestStatus'] in ['READY','FAILED']:break
            if time.monotonic()>deadline:raise TimeoutError('ingestion timeout')
            time.sleep(.5)
        record={'key':row['key'],'policy_id':str(pid),'doc_status':state['docStatus'],'ingest_status':state['ingestStatus'],'chunk_count':state['chunkCount'],'content_hash':state['contentHash']}
        imported.append(record)
        (work/'import-state.json').write_text(json.dumps(imported,ensure_ascii=False,indent=2),encoding='utf-8')
        if state['ingestStatus']!='READY':raise RuntimeError('ingestion failed '+row['key'])
        assert state['contentHash']==row['sha256']
        print(row['key'],'READY',record['chunk_count'],flush=True)
    (HERE/'ingestion.json').write_text(json.dumps(imported,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Import complete; backup directory:',work)

if __name__=='__main__':
    ap=argparse.ArgumentParser();ap.add_argument('--local-maintenance',action='store_true');ap.add_argument('--replace',action='store_true');ap.add_argument('--reingest',action='store_true');a=ap.parse_args();
    if a.replace and a.reingest:ap.error('choose replace or reingest')
    run(a.local_maintenance,a.replace,reingest=a.reingest)