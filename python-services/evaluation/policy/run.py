"""Reproducible local real-retriever comparison; real API rerank requires --real-rerank.
No policy answers or Agent accuracy are scored here. Does not mutate business data.
"""
from pathlib import Path
import argparse,hashlib,json,os,platform,statistics,subprocess,sys,time
from datetime import datetime,timezone
HERE=Path(__file__).resolve().parent;SERVICE=HERE.parents[1];ROOT=SERVICE.parent
sys.path.insert(0,str(SERVICE))

def percentile(values,q):
    if not values:return None
    a=sorted(values);v=(len(a)-1)*q;lo=int(v);hi=min(lo+1,len(a)-1)
    return a[lo]+(a[hi]-a[lo])*(v-lo)

def score(case,result):
    if result.get('error'):return {'status':'FAIL','reason':'execution_error','candidate_hit':None,'hit_at_4':None,'reciprocal_rank':None,'inapplicable_count':None}
    selected=result['selected'];candidates=result['candidates'];gold=set(case['gold_chunk_ids'])
    if case['expected']=='CLARIFY':
        ok=bool(result['clarification']) and not candidates and not selected and result['rerank']['calls']==0
        return {'status':'PASS' if ok else 'FAIL','reason':'clarification_without_retrieval','candidate_hit':None,'hit_at_4':None,'reciprocal_rank':None,'inapplicable_count':0}
    if case['expected']=='NO_ANSWER':
        return {'status':'PENDING','reason':'unanswerable: reviewer must inspect all returned chunks for unsupported conclusions; nearest-neighbor retrieval is not an abstention decision','candidate_hit':None,'hit_at_4':None,'reciprocal_rank':None,'inapplicable_count':None}
    rank=next((i for i,h in enumerate(selected,1) if h['chunk_id'] in gold),None)
    allowed=case.get('allowed_audiences')
    mixed=sum(h['metadata'].get('audience') not in allowed for h in selected) if allowed else 0
    return {'status':'PASS' if rank and mixed==0 else 'FAIL','reason':None if rank and mixed==0 else 'missing_evidence_at_4' if not rank else 'wrong_audience','candidate_hit':any(h['chunk_id'] in gold for h in candidates),'hit_at_4':rank is not None,'first_relevant_rank':rank,'reciprocal_rank':1/rank if rank else 0.0,'inapplicable_count':mixed}

def summarize(rows):
    report={}
    for mode in sorted({r['mode'] for r in rows}):
        a=[r for r in rows if r['mode']==mode];e=[r for r in a if r['case']['expected']=='EVIDENCE'];completed=[r for r in e if not r['result'].get('error')]
        successful=[r for r in a if r['checks']['status']=='PASS'];failed=[r for r in a if r['checks']['status']=='FAIL']
        latency=lambda rs:{'n':len([r for r in rs if r['latency_ms'] is not None]),'p50_ms':percentile([r['latency_ms'] for r in rs if r['latency_ms'] is not None],.5),'p95_ms':percentile([r['latency_ms'] for r in rs if r['latency_ms'] is not None],.95)}
        rate=lambda key:sum(bool(r['checks'].get(key)) for r in e)/len(e) if e else None
        usage=[r['result'].get('rerank',{}).get('usage') for r in a];known=[u for u in usage if u is not None]
        report[mode]={'tasks':len(a),'pass':len(successful),'fail':len(failed),'pending':sum(r['checks']['status']=='PENDING' for r in a),'not_executed':0,'evidence_tasks':len(e),'completed_evidence_tasks':len(completed),'candidate_hit_rate':rate('candidate_hit'),'hit_at_4':rate('hit_at_4'),'mrr_at_4':sum(r['checks'].get('reciprocal_rank') or 0 for r in e)/len(e) if e else None,'inapplicable_chunks':sum(r['checks'].get('inapplicable_count') or 0 for r in a),'latency_all':latency(a),'latency_pass':latency(successful),'latency_fail':latency(failed),'rerank_executed':sum(r['result'].get('rerank',{}).get('executed',False) for r in a),'rerank_request_attempts':sum(r['result'].get('rerank',{}).get('calls',0) for r in a),'usage_records':len(known),'usage':{k:sum(u.get(k,0) for u in known) for k in ['prompt_tokens','completion_tokens','total_tokens']} if known else None,'categories':{},'splits':{}}
        for field,dest in [('category','categories'),('split','splits')]:
            for label in sorted({r['case'][field] for r in a}):
                group=[r for r in a if r['case'][field]==label];report[mode][dest][label]={s:sum(r['checks']['status']==s for r in group) for s in ['PASS','FAIL','PENDING']}
    return report

def main():
    ap=argparse.ArgumentParser();ap.add_argument('--modes',nargs='+',choices=['legacy','hybrid','rerank'],default=['legacy','hybrid','rerank']);ap.add_argument('--real-rerank',action='store_true');ap.add_argument('--limit',type=int);ap.add_argument('--split',choices=['all','dev','validation'],default='all');ap.add_argument('--freeze',action='store_true');ap.add_argument('--case-id',nargs='+');args=ap.parse_args()
    if 'rerank' in args.modes and not args.real_rerank:ap.error('Use --real-rerank to authorize the existing model API, or choose --modes legacy hybrid')
    os.environ['POLICY_RERANK_ENABLED']='true' if args.real_rerank else 'false'
    from AIAnalysis import rag_engine
    if args.freeze:
        if (HERE/'tasks.json').exists():raise RuntimeError('Task set already frozen; use a new version directory to change it')
        with rag_engine.vector_lock:rag_engine._rebuild_lexical()
        chunks=[h.record() for h in rag_engine._lexical.hits]
        (HERE/'chunks.json').write_text(json.dumps(chunks,ensure_ascii=False,indent=2),encoding='utf-8')
        from build_tasks import build
        build(chunks)
    tasks=json.loads((HERE/'tasks.json').read_text(encoding='utf-8'))['cases']
    cases=[c for c in tasks if args.split=='all' or c['split']==args.split]
    if args.case_id:
        unknown=set(args.case_id)-{c['case_id'] for c in tasks}
        if unknown:ap.error('Unknown case IDs: '+', '.join(sorted(unknown)))
        cases=[c for c in cases if c['case_id'] in args.case_id]
        if not cases:ap.error('No cases match the selected split and IDs')
    if args.limit is not None:
        if args.limit<1:ap.error('limit must be positive')
        cases=cases[:args.limit]
    imported=json.loads((HERE/'ingestion.json').read_text(encoding='utf-8'));scope=[r['policy_id'] for r in imported if r['doc_status']=='PUBLISHED' and r['ingest_status']=='READY']
    actual={h.chunk_id:h for h in rag_engine._lexical.hits};frozen=json.loads((HERE/'chunks.json').read_text(encoding='utf-8'))
    assert set(actual)=={h['chunk_id'] for h in frozen},'Corpus changed; do not compare different generations'
    for h in frozen:assert actual[h['chunk_id']].text==h['text'] and actual[h['chunk_id']].metadata==h['metadata']
    run=HERE/'runs'/(datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')+'-'+str(time.time_ns())[-5:]);run.mkdir(parents=True,exist_ok=False)
    config={'git_head':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),'working_tree_modified':bool(subprocess.check_output(['git','status','--porcelain'],cwd=ROOT,text=True).strip()),'python':platform.python_version(),'embedding_model':os.getenv('EMBEDDING_MODEL','BAAI/bge-small-zh-v1.5'),'chunking':{'size':1200,'overlap':250,'adjacent_pdf_pages':True},'retrieval':vars(rag_engine.retrieval_config),'reranker':{'kind':'chat_api_listwise','model':rag_engine.reranker.model,'device':'remote','timeout_seconds':rag_engine.reranker.timeout,'batch_size':rag_engine.reranker.batch_size,'max_chars':rag_engine.reranker.max_chars,'protocol':'candidate-scores-v2','score_range':[0,100]},'scope':scope,'source_hashes':{str(p.relative_to(ROOT)):hashlib.sha256(p.read_bytes()).hexdigest() for p in [HERE/'tasks.json',HERE/'chunks.json',HERE/'materials.json',HERE/'legacy_source.py.txt',Path(__file__),SERVICE/'policy_retrieval.py',SERVICE/'AIAnalysis.py']},'live_embeddings':True,'answer_generation':False,'real_rerank_authorized':args.real_rerank,'split':args.split,'tasks':len(cases),'modes':args.modes,'selected_case_ids':[c['case_id'] for c in cases]}
    (run/'config.json').write_text(json.dumps(config,ensure_ascii=False,indent=2),encoding='utf-8')
    rows=[]
    with (run/'trials.jsonl').open('w',encoding='utf-8') as stream:
        for case in cases:
            for mode in args.modes:
                t=time.perf_counter()
                try:
                    result=rag_engine.retrieve_detailed(case['question'],scope,mode,case.get('trusted_audience'))
                    result={k:([h.record() for h in v] if k in ['vector','bm25','candidates','selected'] else v) for k,v in result.items()}
                except Exception as e:result={'error':type(e).__name__}
                row={'case_id':case['case_id'],'trial_id':case['case_id']+'-'+mode,'mode':mode,'case':case,'latency_ms':round((time.perf_counter()-t)*1000,3),'result':result};row['checks']=score(case,result);rows.append(row)
                stream.write(json.dumps(row,ensure_ascii=False)+'\n');stream.flush()
                print(case['case_id'],mode,row['checks']['status'],flush=True)
    summary=summarize(rows);(run/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    print('RUN',run,flush=True);print(json.dumps(summary,ensure_ascii=False,indent=2))

if __name__=='__main__':main()