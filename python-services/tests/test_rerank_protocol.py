"""Candidate-scores-v2: local validation and RRF preservation; no external calls."""
import json, os, sys, unittest
from pathlib import Path
from unittest.mock import Mock, patch
from types import SimpleNamespace
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from policy_retrieval import Hit, ApiReranker, RerankProtocolError, parse_rerank_scores

class ScoreProtocolTest(unittest.TestCase):
    def encoded(self, rows): return json.dumps({'scores':rows})
    def rows(self): return [{'id':i,'score':i*5} for i in range(1,21)]
    def test_complete_shuffled_numeric_scores_and_endpoints(self):
        rows=[{'id':3,'score':60.5},{'id':1,'score':0},{'id':2,'score':100}]
        self.assertEqual({1:0.0,2:100.0,3:60.5},parse_rerank_scores(self.encoded(rows),{1,2,3}))
    def test_missing_14_reports_exact_candidate(self):
        with self.assertRaises(RerankProtocolError) as caught:
            parse_rerank_scores(self.encoded([r for r in self.rows() if r['id']!=14]),set(range(1,21)))
        self.assertEqual('missing_scores',caught.exception.code)
        self.assertEqual('漏评分：缺少候选14',caught.exception.detail)
    def test_duplicate_and_unknown_id_are_distinct_even_with_wrong_row_count(self):
        for rows,code,detail in [(self.rows()+[{'id':8,'score':50}],'duplicate_id','重复编号：候选8出现两次'),
                                 (self.rows()+[{'id':21,'score':0}],'unknown_id','未知编号：候选21不在本批范围')]:
            with self.subTest(code=code), self.assertRaises(RerankProtocolError) as caught:
                parse_rerank_scores(self.encoded(rows),set(range(1,21)))
            self.assertEqual(code,caught.exception.code);self.assertEqual(detail,caught.exception.detail)
    def test_string_boolean_null_and_container_scores_are_not_numbers(self):
        for score in ['90',True,None,{},[]]:
            with self.subTest(score=score), self.assertRaises(RerankProtocolError) as caught:
                parse_rerank_scores(self.encoded([{'id':5,'score':score}]),{5})
            self.assertEqual('invalid_score',caught.exception.code)
            self.assertEqual('非法分数：候选5的分数不是数字',caught.exception.detail)
    def test_nonfinite_and_out_of_range_scores_are_rejected(self):
        for raw in ['-1','101','1e400','NaN','Infinity','-Infinity',str(10**400)]:
            with self.subTest(raw=raw), self.assertRaises(RerankProtocolError):
                parse_rerank_scores('{"scores":[{"id":1,"score":'+raw+'}]}',{1})
    def test_ids_must_be_integer_numbers(self):
        for cid in ['1',True,1.0,None,[],{}]:
            with self.subTest(cid=cid), self.assertRaises(RerankProtocolError) as caught:
                parse_rerank_scores(self.encoded([{'id':cid,'score':50}]),{1})
            self.assertEqual('invalid_id',caught.exception.code)
    def test_malformed_json_and_duplicate_json_fields_are_rejected(self):
        for raw,code in [('not json','invalid_json'),('```json\n{"scores":[]}\n```','invalid_json'),
                         ('{"scores":[],"scores":[]}','duplicate_json_key'),
                         ('{"scores":[{"id":1,"id":2,"score":80}]}','duplicate_json_key')]:
            with self.subTest(raw=raw), self.assertRaises(RerankProtocolError) as caught:
                parse_rerank_scores(raw,{1})
            self.assertEqual(code,caught.exception.code)
    def test_only_contracted_fields_are_accepted(self):
        for body in [None,[],{}, {'scores':{}}, {'scores':[], 'explanation':'extra'},
                     {'scores':[1]}, {'scores':[{'id':1}]},
                     {'scores':[{'id':1,'score':90,'reason':'extra'}]}]:
            with self.subTest(body=body), self.assertRaises(RerankProtocolError) as caught:
                parse_rerank_scores(json.dumps(body),{1})
            self.assertEqual('invalid_schema',caught.exception.code)

class RerankMappingTest(unittest.TestCase):
    def hits(self,n):
        return [Hit(f'policy-original-long-id-{i}',f'原始政策片段{i}',
                    {'policy_id':'100','source':'规定.pdf','page_range':str(i),'version':'2024'},
                    rrf_score=.01*i) for i in range(1,n+1)]
    def reply(self,rows):
        return SimpleNamespace(choices=[SimpleNamespace(finish_reason='stop',message=SimpleNamespace(content=json.dumps({'scores':rows})))],
                               usage=SimpleNamespace(prompt_tokens=10,completion_tokens=5,total_tokens=15))
    def reranker(self,client,batch='20'):
        with patch.dict(os.environ,{'POLICY_RERANK_ENABLED':'true','POLICY_RERANK_BATCH_SIZE':batch}):return ApiReranker(client)
    def test_payload_uses_only_short_ids_and_mapping_preserves_original_data(self):
        client=Mock();hits=self.hits(3);before=[h.record() for h in hits]
        client.chat.completions.create.return_value=self.reply([{'id':1,'score':25},{'id':2,'score':90},{'id':3,'score':60}])
        out,info=self.reranker(client).rerank('问题',hits)
        sent=client.chat.completions.create.call_args.kwargs
        payload=json.loads(sent['messages'][1]['content'])['candidates']
        self.assertEqual([1,2,3],[r['id'] for r in payload])
        self.assertNotIn('policy-original-long-id',json.dumps(sent['messages']))
        self.assertEqual(['policy-original-long-id-2','policy-original-long-id-3','policy-original-long-id-1'],[h.chunk_id for h in out])
        self.assertEqual([90,60,25],[h.rerank_score for h in out]);self.assertTrue(info['executed'])
        self.assertEqual('candidate-scores-v2',info['protocol']);self.assertEqual([0,100],info['score_range'])
        self.assertEqual(before,[h.record() for h in hits])
        self.assertEqual(hits[1].metadata,out[0].metadata);self.assertEqual(hits[1].text,out[0].text)
    def test_invalid_response_preserves_entire_rrf_list_and_logs_specific_reason(self):
        client=Mock();hits=self.hits(20)
        client.chat.completions.create.return_value=self.reply([{'id':i,'score':20} for i in range(1,21) if i!=14])
        with self.assertLogs('policy_retrieval',level='WARNING') as logs:
            out,info=self.reranker(client).rerank('问题',hits)
        self.assertIs(hits,out);self.assertFalse(info['executed'])
        self.assertEqual('missing_scores',info['reason']);self.assertEqual('漏评分：缺少候选14',info['detail'])
        self.assertTrue(any('漏评分：缺少候选14' in line for line in logs.output))
    def test_multiple_batches_use_request_wide_numbers_and_discard_partial_success(self):
        client=Mock();hits=self.hits(3)
        client.chat.completions.create.side_effect=[self.reply([{'id':2,'score':50},{'id':1,'score':100}]),self.reply([{'id':3,'score':75}])]
        out,info=self.reranker(client,'2').rerank('问题',hits)
        calls=client.chat.completions.create.call_args_list
        self.assertEqual([[1,2],[3]],[[r['id'] for r in json.loads(c.kwargs['messages'][1]['content'])['candidates']] for c in calls])
        self.assertEqual([hits[0].chunk_id,hits[2].chunk_id,hits[1].chunk_id],[h.chunk_id for h in out]);self.assertTrue(info['executed'])
        client.chat.completions.create.side_effect=[self.reply([{'id':2,'score':50},{'id':1,'score':100}]),self.reply([])]
        out,info=self.reranker(client,'2').rerank('问题',hits)
        self.assertIs(hits,out);self.assertEqual('missing_scores',info['reason']);self.assertEqual('漏评分：缺少候选3',info['detail'])
        self.assertEqual(2,info['calls']);self.assertEqual(30,info['usage']['total_tokens'])
    def test_equal_scores_keep_rrf_then_stable_chunk_order(self):
        client=Mock();hits=self.hits(3)
        client.chat.completions.create.return_value=self.reply([{'id':i,'score':50} for i in [2,3,1]])
        out,_=self.reranker(client).rerank('问题',hits)
        self.assertEqual([h.chunk_id for h in reversed(hits)],[h.chunk_id for h in out])

if __name__=='__main__':unittest.main()