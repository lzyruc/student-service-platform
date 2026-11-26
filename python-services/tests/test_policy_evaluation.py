"""The evaluator must not count failed/unknown tasks as successful."""
import importlib.util,unittest
from pathlib import Path
p=Path(__file__).resolve().parents[1]/'evaluation/policy/run.py'
spec=importlib.util.spec_from_file_location('policy_eval',p);ev=importlib.util.module_from_spec(spec);spec.loader.exec_module(ev)
class PolicyScoringTest(unittest.TestCase):
    def case(self,expected='EVIDENCE'):
        return {'gold_chunk_ids':['good'],'expected':expected,'category':'test','split':'validation','allowed_audiences':['ALL','UNDERGRADUATE']}
    def result(self,ids=('good',),aud='ALL'):
        return {'selected':[{'chunk_id':i,'metadata':{'audience':aud}} for i in ids],'candidates':[{'chunk_id':'good'}],'clarification':None,'rerank':{'calls':0,'usage':None}}
    def test_failures_wrong_numbers_and_missing_evidence_cannot_pass(self):
        self.assertEqual('FAIL',ev.score(self.case(),{'error':'TimeoutError'})['status'])
        self.assertEqual('FAIL',ev.score(self.case(),self.result(('bad',)))['status'])
        self.assertEqual('FAIL',ev.score(self.case(),self.result(aud='POSTGRADUATE'))['status'])
    def test_pending_is_not_pass_and_missing_usage_is_not_zero(self):
        result=self.result();case=self.case('NO_ANSWER');checks=ev.score(case,result)
        self.assertEqual('PENDING',checks['status'])
        summary=ev.summarize([{'mode':'hybrid','case':case,'result':result,'checks':checks,'latency_ms':None}])['hybrid']
        self.assertEqual(0,summary['pass']);self.assertEqual(1,summary['pending']);self.assertIsNone(summary['usage']);self.assertIsNone(summary['latency_all']['p50_ms'])
    def test_rates_include_execution_failures_in_denominator(self):
        rows=[]
        for result in [self.result(),{'error':'TimeoutError'}]:
            c=self.case();rows.append({'mode':'hybrid','case':c,'result':result,'checks':ev.score(c,result),'latency_ms':5})
        summary=ev.summarize(rows)['hybrid'];self.assertEqual(.5,summary['hit_at_4']);self.assertEqual(1,summary['fail'])
    def test_clarification_must_not_call_retrieval_or_model(self):
        r=self.result((),None);r['candidates']=[];r['clarification']='请说明学段'
        self.assertEqual('PASS',ev.score(self.case('CLARIFY'),r)['status'])
        r['rerank']['calls']=1
        self.assertEqual('FAIL',ev.score(self.case('CLARIFY'),r)['status'])