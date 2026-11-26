"""No network/model calls: hybrid retrieval and failure/refresh invariants."""
import sys,os,unittest,threading,tempfile
from pathlib import Path
from unittest.mock import Mock,MagicMock,patch
from dataclasses import replace
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from policy_retrieval import Hit,LexicalSnapshot,rrf,tokenize,ApiReranker,audience_scope
import test_managed_knowledge as managed
api=managed.api
Document=managed.Document

class FusionTest(unittest.TestCase):
    def h(self,cid,p='1',text='本科生申请休学条件',aud='UNDERGRADUATE'):
        return Hit(cid,text,{'policy_id':p,'managed':'true','source':'规定.pdf','page_range':'2-3','audience':aud})
    def test_rrf_dedup_accumulation_and_stable_ties(self):
        a,b,c=self.h('a'),self.h('b'),self.h('c')
        rows=rrf([a,a,b],[b,c],60,20)
        self.assertEqual(['b','a','c'],[h.chunk_id for h in rows])
        self.assertAlmostEqual(1/63+1/61,rows[0].rrf_score)
        self.assertAlmostEqual(1/61,rows[1].rrf_score)
        self.assertEqual(('vector','bm25'),rows[0].sources)
        self.assertEqual(['a','b'],[h.chunk_id for h in rrf([b],[a])])
        self.assertEqual('2-3',rows[0].metadata['page_range'])
    def test_normalization_scope_no_match_and_small_corpus(self):
        self.assertEqual(tokenize('ＡＢＣ 休学'),tokenize('abc 休学'))
        idx=LexicalSnapshot([self.h('a','1'),self.h('b','2','研究生退学申请','POSTGRADUATE')])
        self.assertEqual(['a'],[h.chunk_id for h in idx.search('本科休学',{'1'},20)])
        self.assertEqual([],idx.search('火星量子香蕉',{'1'},20))
        self.assertEqual([],idx.search(' ',{'1'},20))
        self.assertEqual([],LexicalSnapshot([]).search('休学',{'1'},20))
    def test_audience_personal_unknown_and_public_other_cohort(self):
        self.assertEqual({'POSTGRADUATE','ALL'},audience_scope('研究生可以休学多久','UNDERGRADUATE')[0])
        self.assertEqual({'UNDERGRADUATE','ALL'},audience_scope('我能否申请休学','UNDERGRADUATE')[0])
        self.assertTrue(audience_scope('我能否申请休学',None)[1])
        self.assertIsNone(audience_scope('学校处分有哪几种')[0])
    def test_reranker_fallback_and_real_scores_validation(self):
        client=Mock();rows=[self.h('a'),self.h('b')]
        with patch.dict(os.environ,{'POLICY_RERANK_ENABLED':'true'}):r=ApiReranker(client)
        client.chat.completions.create.side_effect=TimeoutError()
        out,meta=r.rerank('休学',rows)
        self.assertEqual(rows,out);self.assertFalse(meta['executed']);self.assertEqual(1,meta['calls'])
        client.chat.completions.create.side_effect=None
        reply=MagicMock();reply.usage=None;reply.choices[0].finish_reason='stop';reply.choices[0].message.content='{"scores":[{"id":2,"score":90},{"id":1,"score":10}]}'
        client.chat.completions.create.return_value=reply
        out,meta=r.rerank('休学',rows);self.assertTrue(meta['executed']);self.assertEqual('b',out[0].chunk_id)
        reply.choices[0].message.content='{"scores":[{"id":99,"score":100}]}'
        out,meta=r.rerank('休学',rows);self.assertFalse(meta['executed']);self.assertEqual(rows,out)

    def test_missing_rerank_credentials_falls_back_without_network(self):
        with patch.dict(os.environ,{'POLICY_RERANK_ENABLED':'true','DEEPSEEK_API_KEY':''}):
            rows=[self.h('a')];out,info=ApiReranker().rerank('休学',rows)
        self.assertEqual(rows,out);self.assertEqual('missing_credentials',info['reason']);self.assertEqual(0,info['calls'])
    def test_retrieval_engine_can_start_without_chat_credentials(self):
        with tempfile.TemporaryDirectory() as directory,patch.dict(os.environ,{'DEEPSEEK_API_KEY':''}),patch.object(api,'ChatOpenAI') as llm,patch.object(api,'HuggingFaceEmbeddings'),patch.object(api,'Chroma') as chroma,patch.object(api,'RapidOCR'):
            chroma.return_value.get.return_value={'ids':[],'documents':[],'metadatas':[]}
            engine=api.RAGEngine(directory)
            self.assertIsNone(engine.llm);llm.assert_not_called()
            self.assertEqual([],engine.retrieve('政策',[]))

    def test_legacy_http_alias_also_requires_explicit_java_scope(self):
        with self.assertRaises(api.HTTPException):api.api_student_ask(api.QuestionRequest(question='政策'))

class HybridManagedTest(unittest.TestCase):
    setUp=managed.ManagedKnowledgeTest.setUp
    tearDown=managed.ManagedKnowledgeTest.tearDown
    add_policy=managed.ManagedKnowledgeTest.add_policy
    def test_both_channels_filtered_before_top_k_and_metadata_survives(self):
        self.add_policy('allowed','1')
        for i in range(25):self.add_policy('draft'+str(i),'2')
        result=self.engine.retrieve_detailed('测试政策',['1'])
        self.assertTrue(result['vector']);self.assertTrue(result['bm25'])
        self.assertEqual({'1'},{h.metadata['policy_id'] for h in result['vector']+result['bm25']})
        self.assertEqual('same.pdf',result['selected'][0].metadata['source'])
    def test_update_delete_invalidates_old_chunks_and_preserves_other_policy(self):
        self.add_policy('other','2')
        with tempfile.NamedTemporaryFile(suffix='.txt',delete=False) as f:path=Path(f.name)
        try:
            path.write_text('旧课程休学规则',encoding='utf-8')
            self.engine.ingest_managed_document(str(path),1,'a.txt','规定','OTHER','ALL','UNKNOWN')
            old={h.chunk_id for h in self.engine.retrieve_detailed('旧课程',['1'])['bm25']}
            path.write_text('新课程复学标准',encoding='utf-8')
            self.engine.ingest_managed_document(str(path),1,'a.txt','规定','OTHER','ALL','UNKNOWN')
            new=self.engine.retrieve_detailed('新课程',['1'])
            self.assertTrue(new['bm25']);self.assertFalse(old.intersection(h.chunk_id for h in new['candidates']))
            self.engine.delete_managed_document(1)
            self.assertEqual([],self.engine.retrieve('课程',['1']))
            self.assertEqual(['other'],self.engine.vectorstore.get()['ids'])
        finally:path.unlink(missing_ok=True)
    def test_one_channel_failure_falls_back_but_two_failures_raise(self):
        self.add_policy('a','1')
        with patch.object(self.engine.vectorstore,'similarity_search_with_score',side_effect=TimeoutError()):
            r=self.engine.retrieve_detailed('测试政策',['1']);self.assertTrue(r['selected']);self.assertEqual(['vector:TimeoutError'],r['errors'])
            with patch.object(self.engine._lexical,'search',side_effect=RuntimeError()):
                with self.assertRaises(RuntimeError):self.engine.retrieve('测试政策',['1'])
    def test_empty_scope_no_vector_no_rerank_and_blank_rejected(self):
        with patch.object(self.engine.vectorstore,'similarity_search_with_score') as search:
            self.assertEqual([],self.engine.retrieve('政策',[]));search.assert_not_called()
            with self.assertRaises(ValueError):self.engine.retrieve(' ',['1'])
    def test_failed_rebuild_is_not_published_as_partial_snapshot(self):
        self.add_policy('a','1');self.engine.retrieve('政策',['1'])
        with patch.object(self.engine,'_rebuild_lexical',side_effect=RuntimeError()):
            with self.assertRaises(RuntimeError):self.engine.delete_managed_document(1)
        self.assertIsNone(self.engine._lexical)
        self.assertEqual([],self.engine.retrieve('政策',['1']))

    def test_request_queries_reuse_lexical_index_without_parsing_documents(self):
        self.add_policy('a','1')
        with patch.object(self.engine,'_load_documents',side_effect=AssertionError('query parsed PDF')) as parse:
            with patch.object(self.engine,'_rebuild_lexical',wraps=self.engine._rebuild_lexical) as rebuild:
                for _ in range(3):self.engine.retrieve('政策',['1'])
                self.assertEqual(1,rebuild.call_count);parse.assert_not_called()
    def test_embedding_failure_leaves_previous_index_usable(self):
        self.add_policy('old','1');self.engine.retrieve('政策',['1'])
        with tempfile.NamedTemporaryFile(suffix='.txt',delete=False) as f:path=Path(f.name)
        try:
            path.write_text('新的休学规定',encoding='utf-8')
            with patch.object(self.engine.vectorstore._embedding_function,'embed_documents',side_effect=RuntimeError('embedding failed')):
                with self.assertRaises(RuntimeError):self.engine.ingest_managed_document(str(path),1,'a.txt','政策','OTHER','ALL','UNKNOWN')
            self.assertEqual(['old'],[h.chunk_id for h in self.engine.retrieve_detailed('政策',['1'])['candidates']])
        finally:path.unlink(missing_ok=True)
    def test_read_waits_for_complete_update_generation(self):
        from concurrent.futures import ThreadPoolExecutor,TimeoutError as FutureTimeout
        self.add_policy('old','1');self.engine.retrieve('政策',['1'])
        entered=threading.Event();release=threading.Event();original=self.engine._rebuild_lexical
        def rebuild():
            entered.set()
            if not release.wait(5):raise RuntimeError('test synchronization timeout')
            original()
        with tempfile.NamedTemporaryFile(suffix='.txt',delete=False) as f:path=Path(f.name)
        try:
            path.write_text('新的休学规定',encoding='utf-8')
            with ThreadPoolExecutor(max_workers=2) as pool,patch.object(self.engine,'_rebuild_lexical',side_effect=rebuild):
                update=pool.submit(self.engine.ingest_managed_document,str(path),1,'a.txt','政策','OTHER','ALL','UNKNOWN')
                self.assertTrue(entered.wait(5));read=pool.submit(self.engine.retrieve_detailed,'休学',['1'])
                try:
                    with self.assertRaises(FutureTimeout):read.result(timeout=.05)
                finally:release.set()
                update.result(timeout=5);result=read.result(timeout=5)
                self.assertTrue(result['bm25']);self.assertNotIn('old',{h.chunk_id for h in result['candidates']})
        finally:path.unlink(missing_ok=True)
if __name__=='__main__':unittest.main()