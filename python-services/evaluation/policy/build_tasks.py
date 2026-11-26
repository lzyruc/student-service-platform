"""Freeze task annotations from original page text; independent of retrieval results."""
from pathlib import Path
import json,re
HERE=Path(__file__).resolve().parent
norm=lambda s:re.sub(r'\s+','',s)
# key, question, exact original evidence excerpt, category
SPECS=[
('P01','教师教学基本准则要求老师如何对待教学督导和学生评价？','自觉接受学校和教学单位的教学质量检查','direct'),
('P02','本科毕业论文训练主要培养哪些能力？','旨在培养学生独立提出问题','direct'),
('P03','本科生出境交流前多久要交学习计划，交给谁？','学生赴境外高校学习2周前','colloquial'),
('P03','境外课程按多少学时折合一个学分？','16—17学时对应1学分','exact'),
('P04','本科转专业因伤病可放宽什么要求？','可适当放宽成绩相关要求','direct'),
('P04','想换个本科专业，是随时都能申吗？','转专业工作在每学年春季学期进行','colloquial'),
('P04','本科生转专业管理办法第九条，特殊专长审核要几位教授？','接收学院（系）应组织不少于3名','exact'),
('P05','学生违纪处分办法第四十四条，找人替考会被怎样处分？','代替他人或者让他人代替自己参加考试的','similar_clause'),
('P05','警告、严重警告、记过、留校察看的期限分别是多久？','（一）警告，6个月','exact'),
('P05','考试坐错座位并且不听调整，算哪类违纪？','未在规定的座位参加考试或者不服从座位调整安排的','similar_clause'),
('P06','本科在线课程的所有权、使用权和教师权利怎么规定？','其所有权和使用权归学校所有','direct'),
('P06','网课上线以后老师还要更新内容吗？','及时更新课程内容','colloquial'),
('P07','本科生学籍管理规定第二十一条，因病要停课多少天应休学？','须停课30天及以上进行治疗','exact'),
('P07','本科生非服役原因休学，累计最多几年？','累计不得超过2学年','cohort'),
('P07','我申请休学应该准备什么，谁审批？','由本人提出休学申请并附相关证明或支撑材料','personal'),
('P08','本科同一门课能申请几次缓考，补考课能缓考吗？','同一门课程原则上只可申请一次缓考','direct'),
('P08','本科考试线上线下同时考，四同原则是什么？','同一套试题、同步组织实施、同一阅卷团队、同一评分标准','exact'),
('P09','研究生休学申请要先经过导师同意吗？','导师及所在学院审查同意的','cohort'),
('P09','研究生转学申请在一年中哪几个月受理？','学校每年5月、11月受理转学申请','cohort'),
('P10','生病请假两天，找班主任还是学院主管领导批？','请假三日（含）以内的，由学生班主任审批','colloquial'),
('P11','学生门诊医药费报销一般要交哪些基础材料？','就诊当天的门（急）诊病历或诊断证明书','direct'),
('P12','科研经费出差，住宿费允许比限额标准上浮多少？','所列标准上浮80%范围内凭票据实报销','similar_clause'),
('P13','教师教学事故分成哪几个等级？','教学事故分为一般教学事故、严重教学事故和重大教学事故','direct'),
('P13','学生发现老师教学事故，应该向哪里报告并提交什么？','学生或教职工可向教学活动主责单位、学校教学管理部门报告','direct'),
('P14','2026年国庆节放假几天，哪些日期要调课？','10月1日至7日放假调休','calendar'),
('P15','求是学术品牌研究项目允许哪些学段的团队申报？','品牌研究项目适用于全校在读本科生和研究生','cohort'),
]

def build(chunks):
    materials=json.loads((HERE/'materials.json').read_text(encoding='utf-8'))
    imported={r['key']:r for r in json.loads((HERE/'ingestion.json').read_text(encoding='utf-8'))}
    cases=[]
    for i,(key,q,anchor,category) in enumerate(SPECS,1):
        pages=json.loads((HERE/(key+'.pages.json')).read_text(encoding='utf-8'))
        page_hits=[n for n,t in enumerate(pages,1) if norm(anchor) in norm(t)]
        assert page_hits,(key,anchor,'not in source')
        pid=imported[key]['policy_id']
        gold=[c['chunk_id'] for c in chunks if str(c['metadata']['policy_id'])==pid and norm(anchor) in norm(c['text'])]
        assert gold,(key,anchor,'not in chunks')
        cases.append({'case_id':f'Q{i:02}','split':'dev' if i<=8 else 'validation','category':category,'question':q,'trusted_audience':'UNDERGRADUATE' if i in [15,18] else None,'expected':'EVIDENCE','material_key':key,'policy_id':pid,'evidence_excerpt':anchor,'physical_pages':page_hits,'gold_chunk_ids':gold,'must':'same allowed scope, original evidence and metadata; no unsupported cohort','scoring':'candidate hit, hit@4 and reciprocal rank require an annotated original chunk, not just a title hit'})
    for q,expected,category in [('学生能不能在宿舍养猫？','NO_ANSWER','unanswerable'),('学校火星交换项目的奖学金申请金额是多少？','NO_ANSWER','unanswerable'),('我能否申请休学？','CLARIFY','insufficient'),('我转专业该怎样办理？','CLARIFY','insufficient')]:
        i=len(cases)+1;cases.append({'case_id':f'Q{i:02}','split':'validation','category':category,'question':q,'trusted_audience':None,'expected':expected,'gold_chunk_ids':[],'scoring':'CLARIFY must have no retrieval and no rerank calls; NO_ANSWER relevance requires review, do not count nearest neighbors as supporting facts'})
    for case in cases:
        q=case['question'];case['allowed_audiences']=['UNDERGRADUATE','ALL'] if '本科' in q else ['POSTGRADUATE','ALL'] if '研究生' in q else ['UNDERGRADUATE','ALL'] if case['case_id']=='Q15' else None
    (HERE/'tasks.json').write_text(json.dumps({'version':'policy-tasks-v1.1','annotation':'source excerpts verified by code; authored by Codex, not human acceptance','dev_count':8,'validation_count':22,'cases':cases},ensure_ascii=False,indent=2),encoding='utf-8')

if __name__=='__main__':build(json.loads((HERE/'chunks.json').read_text(encoding='utf-8')))