package com.college.student_service_platform;

import com.college.student_service_platform.agent.*;
import com.college.student_service_platform.agent.academic.*;
import com.college.student_service_platform.agent.certificate.*;
import com.college.student_service_platform.common.*;
import com.college.student_service_platform.controller.*;
import com.college.student_service_platform.config.AuthFilter;
import com.college.student_service_platform.dto.*;
import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import com.college.student_service_platform.service.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentCertificateFlowTest {
    @TempDir Path uploads;
    ConversationTestSupport.Fixture f;
    JdbcTemplate jdbc;
    CertificateApplyService applications;
    AgentCertificateService certificates;
    FileService files;
    DataSourceTransactionManager manager;
    ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    CertificateSkill skill;
    AgentIdentityContext a=new AgentIdentityContext(101,"20260001"),b=new AgentIdentityContext(102,"20260002");
    long conversation;
    @BeforeEach void setup() throws Exception {
        f=ConversationTestSupport.create();jdbc=f.jdbc();manager=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        for (String col:List.of("name VARCHAR(100)","class_name VARCHAR(100)","major VARCHAR(100)","grade VARCHAR(50)","education_level VARCHAR(20)","id_card_no VARCHAR(18)","contact VARCHAR(100)")) jdbc.execute("ALTER TABLE t_student ADD "+col);
        jdbc.update("UPDATE t_student SET name = CASE WHEN id = 101 THEN '张三' ELSE '李四' END, class_name='计科',major='计算机科学与技术',grade='2026',education_level='本科'");
        jdbc.execute("ALTER TABLE t_user ADD username VARCHAR(100)");jdbc.update("INSERT INTO t_user(id,username,role_code,status) VALUES (10,'admin','admin',1)");
        jdbc.execute("CREATE TABLE t_file(id BIGINT PRIMARY KEY, original_name VARCHAR(255),stored_name VARCHAR(255),file_path VARCHAR(500),file_type VARCHAR(100),file_size BIGINT,uploader_id BIGINT,business_type VARCHAR(100),created_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_certificate_apply(id BIGINT PRIMARY KEY,student_no VARCHAR(50),certificate_type VARCHAR(100),apply_status VARCHAR(50),extra_data VARCHAR(500),file_id BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_approval_task(id BIGINT PRIMARY KEY,apply_id BIGINT,node_order INT,approver_id BIGINT,approver_name VARCHAR(100),approval_status VARCHAR(50),opinion VARCHAR(500),handled_at TIMESTAMP,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_notification(id BIGINT PRIMARY KEY,file_id BIGINT)");
        String sql=Files.readString(Path.of("docs/sql/migrations/2026-11-26-agent-certificates.sql")).replace("USE student_platform;","").replace("SET NAMES utf8mb4;","").replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","");
        for (String statement:sql.split(";")) if(!statement.isBlank()) jdbc.execute(statement);
        String typesSql=Files.readString(Path.of("docs/sql/migrations/2026-11-26-agent-certificate-types.sql")).replace("USE student_platform;","").replace("SET NAMES utf8mb4;","");
        for(String statement:typesSql.replaceAll("(?m)^--.*$", "").split(";"))if(!statement.isBlank())jdbc.execute(statement);
        applications=new CertificateApplyService(jdbc,new CertificateFileService(jdbc,mapper,uploads.toString()));
        files=new FileService(jdbc,uploads.toString());certificates=new AgentCertificateService(jdbc,applications,files,f.repository(),mapper,manager);
        skill=new CertificateSkill(certificates,mapper);conversation=f.service().create(ConversationTestSupport.request(a.studentNo()),null).id();
    }
    private long count(String table) {return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    private AgentRequestContext context(AgentConversationService.ChatInput input) {
        var analysis=mock(AcademicAnalysisReadContext.class);when(analysis.studentNo()).thenReturn(input.identity().studentNo());
        return new AgentRequestContext(input.identity(),new AgentConversationContext(input.conversationId(),input.agentRequest().history()),input.agentRequest().message(),analysis,System.nanoTime(),Duration.ofMinutes(3),4,12);
    }
    private Card savedDraft(String purpose) {
        var input=f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"申请在校证明");var c=context(input);
        long applicationsBefore=count("t_certificate_apply"),draftsBefore=count("agent_certificate_draft");
        var result=skill.execute(CertificateSkill.PREPARE,"{\"certificateType\":\"在校证明\",\"purpose\":\""+purpose+"\"}",c);assertEquals("OK",result.status());
        assertEquals(applicationsBefore,count("t_certificate_apply"));assertEquals(draftsBefore,count("agent_certificate_draft"));
        var response=new AgentChatResponse(c.certificates().answer(),"COMPLETED",1,List.of());
        return f.service().saveExchange(input,response,id->certificates.saveCards(c,id)).cards().get(0);
    }
    @Test void draftIsOnlySavedWithConversationAndConfirmationIsIdempotent() {
        var card=savedDraft("实习");assertTrue(card.canConfirm());assertEquals("张三",card.studentName());assertEquals(1,count("agent_certificate_draft"));
        assertEquals(1,certificates.conversationCards(conversation,a).size());
        var first=certificates.confirm(card.draftId(),card.version(),a);var repeated=certificates.confirm(card.draftId(),card.version(),a);
        assertEquals(first.applicationId(),repeated.applicationId());assertEquals("待审核",first.status());assertFalse(first.fileAvailable());assertFalse(first.canConfirm());
        assertEquals(1,count("t_certificate_apply"));assertEquals(1,count("t_approval_task"));assertEquals("SUBMITTED",jdbc.queryForObject("SELECT draft_status FROM agent_certificate_draft",String.class));
        assertEquals(first.applicationId(),certificates.getDraft(card.draftId(),a).applicationId());
        assertEquals(first.applicationId(),certificates.conversationCards(conversation,a).get(0).cards().get(0).applicationId());
    }
    @Test void retriedPreparationReusesPendingDraftButDoesNotPermanentlyBlockNewApplications() {
        var first=savedDraft("实习");var retried=savedDraft("实习");assertEquals(first.draftId(),retried.draftId());assertEquals(1,count("agent_certificate_draft"));
        certificates.confirm(first.draftId(),1,a);assertEquals(1,count("t_certificate_apply"));
        var next=savedDraft("实习");assertNotEquals(first.draftId(),next.draftId());certificates.confirm(next.draftId(),1,a);assertEquals(2,count("t_certificate_apply"));
    }
    @Test void concurrentConfirmationsCreateExactlyOneBusinessRecord() throws Exception {
        var draft=savedDraft("实习");var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(8);
        try {
            List<Future<Card>> futures=new ArrayList<>();
            for(int i=0;i<16;i++)futures.add(pool.submit(()->{start.await();return certificates.confirm(draft.draftId(),draft.version(),a);}));
            start.countDown();Set<Long> ids=new HashSet<>();for(var future:futures)ids.add(future.get(10,TimeUnit.SECONDS).applicationId());
            assertEquals(1,ids.size());assertEquals(1,count("t_certificate_apply"));assertEquals(1,count("t_approval_task"));
        } finally {pool.shutdownNow();}
    }
    @Test void revisedContentRejectsOldConfirmationButAllowsDifferentPurposeApplications() {
        var draft=savedDraft("实习");var revised=certificates.revise(draft.draftId(),1,"奖学金材料",a);
        assertEquals(2,revised.version());assertEquals("奖学金材料",revised.purpose());
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,()->certificates.confirm(draft.draftId(),1,a)).getStatus());
        assertEquals(0,count("t_certificate_apply"));certificates.confirm(draft.draftId(),2,a);
        var second=savedDraft("就业");certificates.confirm(second.draftId(),1,a);assertEquals(2,count("t_certificate_apply"));
    }
    @Test void otherStudentCannotReadConfirmReviseListCardsOrReadApplicationAndFile() throws Exception {
        var draft=savedDraft("实习");
        assertThrows(ApiException.class,()->certificates.getDraft(draft.draftId(),b));
        assertThrows(ApiException.class,()->certificates.confirm(draft.draftId(),1,b));
        assertThrows(ApiException.class,()->certificates.revise(draft.draftId(),1,"其他",b));
        assertThrows(ApiException.class,()->certificates.conversationCards(conversation,b));
        var submitted=certificates.confirm(draft.draftId(),1,a);
        assertThrows(ApiException.class,()->certificates.applicationCard(submitted.applicationId(),b));
        assertThrows(ApiException.class,()->applications.enrollmentProfile(new AgentIdentityContext(a.studentId(),b.studentNo())));
        var decision=new CertificateDecisionRequest();decision.setDecision("approved");decision.setOpinion("同意");
        new TransactionTemplate(manager).executeWithoutResult(tx->applications.decide(submitted.applicationId(),decision,10L,"admin"));
        var approved=certificates.applicationCard(submitted.applicationId(),a);assertEquals("已通过",approved.status());assertTrue(approved.fileAvailable());assertTrue(approved.downloadPath().startsWith("/api/file/download/"));
        Long fileId=applications.detail(submitted.applicationId()).getApply().getFileId();
        var controller=new FileController(files,mock(UserIdentityService.class));
        assertEquals(HttpStatus.OK,controller.downloadFile(fileId,ConversationTestSupport.request(a.studentNo())).getStatusCode());
        assertThrows(ApiException.class,()->controller.downloadFile(fileId,ConversationTestSupport.request(b.studentNo())));
        Files.delete(files.getFilePath(files.getFileById(fileId)));assertFalse(certificates.applicationCard(submitted.applicationId(),a).fileAvailable());
        jdbc.update("DELETE FROM t_file WHERE id = ?",fileId);assertFalse(certificates.applicationCard(submitted.applicationId(),a).fileAvailable());
    }
    @Test void missingPurposeExpiredDraftAndInvalidToolArgumentsCannotSubmit() {
        var input=f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"帮我开证明");var c=context(input);
        var result=skill.execute(CertificateSkill.PREPARE,"{}",c);assertEquals("NEEDS_INPUT",((Output)result.data()).status());
        assertNull(c.certificates().proposal());assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
        for(String args:List.of("{\"certificateType\":\"在校证明\",\"purpose\":\"实习\",\"studentNo\":\"20260002\"}","{\"certificateType\":\"在校证明\",\"purpose\":\"实习\",\"confirm\":true}","{\"certificateType\":\"在校证明\",\"purpose\":\"A\",\"purpose\":\"B\"}","{\"draftId\":\"abc\"}"))assertEquals("INVALID_ARGUMENT",skill.execute(CertificateSkill.PREPARE,args,c).status());
        assertEquals(3,skill.definitions().size());assertFalse(skill.definitions().stream().anyMatch(d->d.name().contains("confirm") || d.name().contains("submit")));
        var draft=savedDraft("实习");jdbc.update("UPDATE agent_certificate_draft SET expires_at = ?",LocalDateTime.now().minusMinutes(1));
        assertFalse(certificates.getDraft(draft.draftId(),a).canConfirm());assertThrows(ApiException.class,()->certificates.confirm(draft.draftId(),1,a));assertEquals(0,count("t_certificate_apply"));
    }
    @Test void formalSubmissionFailureRollsBackAndCanRetryWithoutLosingDraft() {
        var draft=savedDraft("实习");jdbc.execute("ALTER TABLE t_approval_task ADD CONSTRAINT fail_approval CHECK (approval_status <> '待处理')");
        assertThrows(RuntimeException.class,()->certificates.confirm(draft.draftId(),1,a));
        assertEquals(0,count("t_certificate_apply"));assertEquals(0,count("t_approval_task"));assertTrue(certificates.getDraft(draft.draftId(),a).canConfirm());
        jdbc.execute("ALTER TABLE t_approval_task DROP CONSTRAINT fail_approval");certificates.confirm(draft.draftId(),1,a);assertEquals(1,count("t_certificate_apply"));
    }
    @Test void conversationConflictAndCardSaveFailureLeaveNoDraftOrOfficialRecord() {
        var input=f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"实习证明");var c=context(input);skill.execute(CertificateSkill.PREPARE,"{\"certificateType\":\"在校证明\",\"purpose\":\"实习\"}",c);
        var response=new AgentChatResponse("请确认草稿","COMPLETED",1,List.of());
        assertThrows(IllegalStateException.class,()->f.service().saveExchange(input,response,id->{certificates.saveCards(c,id);throw new IllegalStateException("save failed");}));
        assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("agent_certificate_card"));assertEquals(0,count("agent_conversation_message"));
        f.service().saveExchange(input,new AgentChatResponse("并发会话已保存","COMPLETED",0,List.of()));
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,()->f.service().saveExchange(input,response,id->certificates.saveCards(c,id))).getStatus());
        assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
    }
    @Test void changedStudentProfileRequiresFreshPreviewVersion() {
        var draft=savedDraft("实习");jdbc.update("UPDATE t_student SET major = '软件工程' WHERE id = 101");
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,()->certificates.confirm(draft.draftId(),1,a)).getStatus());
        assertEquals(0,count("t_certificate_apply"));assertEquals("计算机科学与技术",certificates.getDraft(draft.draftId(),a).major());
        var revised=certificates.revise(draft.draftId(),1,"实习",a);assertEquals("软件工程",revised.major());
        assertThrows(ApiException.class,()->certificates.confirm(draft.draftId(),1,a));certificates.confirm(draft.draftId(),2,a);assertEquals(1,count("t_certificate_apply"));
    }

    private Card savedApplicationDraft(String type,String purpose,String startAt,String endAt) {
        var input=f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"准备"+type);
        var c=context(input);var args=mapper.createObjectNode().put("certificateType",type).put("purpose",purpose).put("startAt",startAt).put("endAt",endAt);
        assertEquals("OK",skill.execute(CertificateSkill.PREPARE,args.toString(),c).status());
        return f.service().saveExchange(input,new AgentChatResponse(c.certificates().answer(),"COMPLETED",1,List.of()),id->certificates.saveCards(c,id)).cards().get(0);
    }
    @Test void leaveRequiresPurposeAndBothValidDatesWhileSealNeedsOnlyPurpose() {
        var c=context(f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"我要请假"));
        for(var args:List.of(
                mapper.createObjectNode().put("certificateType","请假条"),
                mapper.createObjectNode().put("certificateType","请假条").put("purpose","就医"),
                mapper.createObjectNode().put("certificateType","请假条").put("purpose","就医").put("startAt","2026-11-27"))) {
            var out=skill.execute(CertificateSkill.PREPARE,args.toString(),c);
            assertEquals("OK",out.status());assertEquals("NEEDS_INPUT",((Output)out.data()).status());assertTrue(c.certificates().references().isEmpty());
        }
        assertTrue(c.certificates().answer().contains("结束日期"));
        for(var dates:List.of(List.of("2026-02-30","2026-03-01"),List.of("2026-11-28","2026-11-27"),List.of("明天","后天"),List.of("2026-1-2","2026-1-3"))) {
            var args=mapper.createObjectNode().put("certificateType","请假条").put("purpose","就医").put("startAt",dates.get(0)).put("endAt",dates.get(1));
            assertEquals("INVALID_ARGUMENT",skill.execute(CertificateSkill.PREPARE,args.toString(),c).status());
        }
        assertTrue(c.certificates().proposals().isEmpty());assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
        assertEquals("READY_FOR_CONFIRMATION",((Output)skill.execute(CertificateSkill.PREPARE,"{\"certificateType\":\"用章申请\",\"purpose\":\"实习协议盖章\"}",c).data()).status());
        assertEquals("",c.certificates().proposal().startAt());assertEquals(0,count("t_certificate_apply"));
    }
    @Test void twoTypesShareChatCommitButRequireSeparateConfirmationsAndOriginalApproval() throws Exception {
        var input=f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"请假就医，并给实习协议盖章");var c=context(input);
        assertEquals("OK",skill.execute(CertificateSkill.PREPARE,"{\"certificateType\":\"请假条\",\"purpose\":\"就医\",\"startAt\":\"2026-11-27\",\"endAt\":\"2026-11-28\"}",c).status());
        assertEquals("OK",skill.execute(CertificateSkill.PREPARE,"{\"certificateType\":\"用章申请\",\"purpose\":\"实习协议盖章\"}",c).status());
        assertEquals(2,c.certificates().proposals().size());assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
        var result=f.service().saveExchange(input,new AgentChatResponse(c.certificates().answer(),"COMPLETED",1,List.of()),id->certificates.saveCards(c,id));
        assertEquals(2,result.cards().size());assertEquals(2,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
        var leave=result.cards().get(0);assertEquals("请假条",leave.certificateType());assertEquals("2026-11-27",leave.startAt());assertEquals("2026-11-28",leave.endAt());
        var pendingSeal=result.cards().get(1);assertEquals("用章申请",pendingSeal.certificateType());assertEquals("",pendingSeal.startAt());
        var submitted=certificates.confirm(leave.draftId(),1,a);assertEquals("请假条",submitted.certificateType());assertEquals("待审核",submitted.status());assertFalse(submitted.fileAvailable());
        assertTrue(certificates.getDraft(pendingSeal.draftId(),a).canConfirm());assertEquals(1,count("t_certificate_apply"));
        var extra=mapper.readTree(applications.detail(submitted.applicationId()).getApply().getExtraData());
        assertEquals("就医",extra.path("reason").asText());assertEquals("2026-11-27",extra.path("startAt").asText());assertEquals("2026-11-28",extra.path("endAt").asText());
        var seal=certificates.confirm(pendingSeal.draftId(),1,a);assertEquals("用章申请",seal.certificateType());assertEquals(2,count("t_approval_task"));
        for(var card:List.of(submitted,seal)) {
            assertThrows(ApiException.class,()->certificates.applicationCard(card.applicationId(),b));
            assertThrows(ApiException.class,()->certificates.getDraft(card.draftId(),b));assertThrows(ApiException.class,()->certificates.confirm(card.draftId(),1,b));
            var decision=new CertificateDecisionRequest();decision.setDecision("approved");decision.setOpinion("同意");
            new TransactionTemplate(manager).executeWithoutResult(tx->applications.decide(card.applicationId(),decision,10L,"admin"));
            var approved=certificates.applicationCard(card.applicationId(),a);assertEquals("已通过",approved.status());assertTrue(approved.fileAvailable());
            var fileId=applications.detail(card.applicationId()).getApply().getFileId();var controller=new FileController(files,mock(UserIdentityService.class));
            assertEquals(HttpStatus.OK,controller.downloadFile(fileId,ConversationTestSupport.request(a.studentNo())).getStatusCode());
            assertThrows(ApiException.class,()->controller.downloadFile(fileId,ConversationTestSupport.request(b.studentNo())));
            try(var doc=new org.apache.poi.xwpf.usermodel.XWPFDocument(Files.newInputStream(files.getFilePath(files.getFileById(fileId))))) {
                String text=doc.getParagraphs().stream().map(org.apache.poi.xwpf.usermodel.XWPFParagraph::getText).collect(java.util.stream.Collectors.joining("\n"));
                assertTrue(text.contains(card.certificateType()));assertTrue(text.contains(card.purpose()));
                if("请假条".equals(card.certificateType())) {assertTrue(text.contains(card.startAt()));assertTrue(text.contains(card.endAt()));}
            }
        }
        var query=context(f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"查请假"));
        var list=certificates.list(query,"请假条");assertEquals(1,list.items().size());assertEquals("请假条",list.items().get(0).certificateType());
        assertEquals(0,applications.listApplicationsForStudent(b,null).size());assertEquals(2,applications.listApplicationsForStudent(a,null).size());
    }
    @Test void draftReuseIncludesTypeAndPeriodAndDateEditsInvalidateOldConfirmation() {
        var school=savedDraft("参加活动");var seal=savedApplicationDraft("用章申请","参加活动","","");
        var leave=savedApplicationDraft("请假条","参加活动","2026-11-27","2026-11-28");
        var retry=savedApplicationDraft("请假条","参加活动","2026-11-27","2026-11-28");assertEquals(leave.draftId(),retry.draftId());
        var later=savedApplicationDraft("请假条","参加活动","2026-12-01","2026-12-02");assertNotEquals(leave.draftId(),later.draftId());
        assertEquals(4,count("agent_certificate_draft"));assertNotEquals(school.draftId(),seal.draftId());assertNotEquals(seal.draftId(),leave.draftId());
        var revised=certificates.revise(leave.draftId(),1,"请假条","参加活动","2026-11-28","2026-11-29",a);assertEquals(2,revised.version());
        assertThrows(ApiException.class,()->certificates.confirm(leave.draftId(),1,a));assertEquals(0,count("t_certificate_apply"));
        var submitted=certificates.confirm(leave.draftId(),2,a);assertEquals("2026-11-28",submitted.startAt());assertEquals("2026-11-29",submitted.endAt());
        assertEquals(submitted.applicationId(),certificates.confirm(leave.draftId(),2,a).applicationId());assertEquals(1,count("t_certificate_apply"));
    }
    @Test void leaveAndSealConcurrentConfirmationsRemainIdempotent() throws Exception {
        var pool=Executors.newFixedThreadPool(8);
        try {
            int expected=0;
            for(String type:List.of("请假条","用章申请")) {
                var draft=savedApplicationDraft(type,"参加活动","2026-11-27","2026-11-28");
                var start=new CountDownLatch(1);List<Future<Card>> futures=new ArrayList<>();
                for(int i=0;i<16;i++)futures.add(pool.submit(()->{start.await();return certificates.confirm(draft.draftId(),1,a);}));
                start.countDown();Set<Long> ids=new HashSet<>();for(var future:futures)ids.add(future.get(10,TimeUnit.SECONDS).applicationId());
                assertEquals(1,ids.size());assertEquals(++expected,count("t_certificate_apply"));assertEquals(expected,count("t_approval_task"));
            }
        } finally {pool.shutdownNow();}
    }
    @Test void leaveRevisionEndpointValidatesDatesOwnershipAndContentVersion() throws Exception {
        var draft=savedApplicationDraft("请假条","就医","2026-11-27","2026-11-28");
        var jwt=new JwtUtil("0123456789abcdef0123456789abcdef","test",Duration.ofHours(1));
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new AgentCertificateController(certificates,f.service())).setControllerAdvice(new GlobalExceptionHandler()).addFilters(new AuthFilter(jwt,mapper)).build();
        String url="/api/student/agent/certificate-drafts/"+draft.draftId(),ta="Bearer "+jwt.createToken(a.studentNo(),"student"),tb="Bearer "+jwt.createToken(b.studentNo(),"student");
        var body=mapper.createObjectNode().put("expectedVersion",1).put("certificateType","请假条").put("purpose","复诊").put("startAt","2026-11-28").put("endAt","2026-11-29");
        mvc.perform(patch(url).header("Authorization",tb).contentType(MediaType.APPLICATION_JSON).content(body.toString())).andExpect(status().isNotFound());
        mvc.perform(patch(url).header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(body.deepCopy().put("endAt","2026-11-27").toString())).andExpect(status().isBadRequest());
        mvc.perform(patch(url).header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(body.deepCopy().put("studentNo",b.studentNo()).toString())).andExpect(status().isBadRequest());
        mvc.perform(patch(url).header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(body.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2)).andExpect(jsonPath("$.data.startAt").value("2026-11-28"));
        mvc.perform(post(url+"/confirm").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1}")).andExpect(status().isConflict());
        assertEquals(0,count("t_certificate_apply"));
        mvc.perform(post(url+"/confirm").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":2}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.certificateType").value("请假条"));
    }
    @Test void controlledModelPreparesLeaveAndSealWithoutAcademicParsingOrAutomaticSubmission() {
        var model=mock(DeepSeekClient.class);var academic=mock(AcademicToolExecutor.class);var analysis=mock(AcademicAnalysisReadContext.class);
        when(analysis.studentNo()).thenReturn(a.studentNo());when(academic.beginRequest(any(AgentIdentityContext.class))).thenReturn(analysis);when(academic.definitions()).thenReturn(List.of());
        var first=call(CertificateSkill.PREPARE,"{\"certificateType\":\"请假条\",\"purpose\":\"就医\",\"startAt\":\"2026-11-27\",\"endAt\":\"2026-11-28\"}").message();
        first.withArray("tool_calls").addObject().put("id","call2").put("type","function").putObject("function").put("name",CertificateSkill.PREPARE).put("arguments","{\"certificateType\":\"用章申请\",\"purpose\":\"实习协议盖章\"}");
        when(model.complete(any(),anyList(),anyString())).thenReturn(new DeepSeekReply(first,"tool_calls"),answer("已经全部提交成功，GPA为100"));
        var properties=new AgentProperties();properties.getAcademic().setPromptFile("");
        var chats=new ConversationChatService(f.service(),new SingleAgentService(model,academic,properties,mapper,new AcademicSkill(properties),null,skill),certificates);
        var result=chats.chat(chats.prepare(new ConversationChatRequest(conversation,"请假就医，并给实习协议盖章"),ConversationTestSupport.request(a.studentNo())),event->{});
        assertEquals("COMPLETED",result.status());assertEquals(2,result.cards().size());assertTrue(result.cards().stream().allMatch(Card::canConfirm));
        assertTrue(result.answer().contains("2份"));assertTrue(result.answer().contains("确认"));assertFalse(result.answer().contains("提交成功"));
        assertEquals(0,count("t_certificate_apply"));verify(analysis,never()).getSnapshot();verify(analysis,never()).getAcademicContext();verify(academic,never()).execute(anyString(),anyString(),any());
        verify(model,times(2)).complete(any(),anyList(),anyString());
    }
    @Test void legacyPrepareToolStillCreatesOnlyEnrollmentDraft() {
        var c=context(f.service().prepareChat(ConversationTestSupport.request(a.studentNo()),conversation,"准备实习证明"));
        assertEquals("OK",skill.execute(CertificateSkill.LEGACY_PREPARE,"{\"purpose\":\"实习\"}",c).status());assertEquals("在校证明",c.certificates().proposal().certificateType());
        assertFalse(skill.definitions().stream().anyMatch(d->CertificateSkill.LEGACY_PREPARE.equals(d.name())));
    }
    private DeepSeekReply call(String tool,String args) {
        ObjectNode node=mapper.createObjectNode().put("role","assistant").putNull("content");node.putArray("tool_calls").addObject().put("id","call1").put("type","function").putObject("function").put("name",tool).put("arguments",args);return new DeepSeekReply(node,"tool_calls");
    }
    private DeepSeekReply answer(String text) {return new DeepSeekReply(mapper.createObjectNode().put("role","assistant").put("content",text),"stop");}
    @Test void controlledModelUsesSameLoopNeverAnalyzesTranscriptAndCannotClaimSubmission() {
        var model=mock(DeepSeekClient.class);var academic=mock(AcademicToolExecutor.class);var analysis=mock(AcademicAnalysisReadContext.class);when(analysis.studentNo()).thenReturn(a.studentNo());
        when(academic.beginRequest(any(AgentIdentityContext.class))).thenReturn(analysis);when(academic.definitions()).thenReturn(List.of());
        var properties=new AgentProperties();properties.getAcademic().setPromptFile("");
        when(model.complete(any(),anyList(),anyString())).thenAnswer(new org.mockito.stubbing.Answer<DeepSeekReply>() {int n;
            public DeepSeekReply answer(org.mockito.invocation.InvocationOnMock invocation) {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(0,count("agent_certificate_draft"));assertEquals(0,count("t_certificate_apply"));
                return n++==0?call(CertificateSkill.PREPARE,"{\"certificateType\":\"在校证明\",\"purpose\":\"实习\"}"):AgentCertificateFlowTest.this.answer("已提交成功，编号123，GPA为100。");
            }});
        var agent=new SingleAgentService(model,academic,properties,mapper,new AcademicSkill(properties),null,skill);
        var chats=new ConversationChatService(f.service(),agent,certificates);List<AgentExecutionEvent> events=new ArrayList<>();
        var result=chats.chat(chats.prepare(new ConversationChatRequest(conversation,"实习需要在校证明，帮我申请"),ConversationTestSupport.request(a.studentNo())),event->{assertNotEquals("cards",event.type());events.add(event);});
        assertEquals("COMPLETED",result.status());assertEquals(1,result.cards().size());assertTrue(result.cards().get(0).canConfirm());assertTrue(result.answer().contains("确认"));assertFalse(result.answer().contains("提交成功"));assertFalse(result.answer().contains("GPA"));
        verify(analysis,never()).getSnapshot();verify(analysis,never()).getAcademicContext();verify(academic,never()).execute(anyString(),anyString(),any());assertEquals(0,count("t_certificate_apply"));
    }
    @Test void missingPolicyInstructionsDoNotBlockDraftAndModelFailureDoesNotSaveIt() {
        var academic=mock(AcademicToolExecutor.class);var analysis=mock(AcademicAnalysisReadContext.class);when(analysis.studentNo()).thenReturn(a.studentNo());when(academic.beginRequest(any(AgentIdentityContext.class))).thenReturn(analysis);when(academic.definitions()).thenReturn(List.of());
        var policy=mock(com.college.student_service_platform.agent.policy.PolicySkill.class);when(policy.instructions()).thenReturn("政策不可用时不要影响办理");
        when(policy.definition()).thenReturn(new AcademicToolDefinition("search_policy_documents","政策查询",mapper.createObjectNode().put("type","object")));
        when(policy.execute(anyString(),any())).thenReturn(new AcademicToolResult<>("search_policy_documents","SERVICE_UNAVAILABLE","暂无政策服务",null));
        var model=mock(DeepSeekClient.class);var firstNode=call("search_policy_documents","{\"question\":\"在校证明办理\"}").message();
        firstNode.withArray("tool_calls").addObject().put("id","call2").put("type","function").putObject("function").put("name",CertificateSkill.PREPARE).put("arguments","{\"certificateType\":\"在校证明\",\"purpose\":\"实习\"}");
        when(model.complete(any(),anyList(),anyString())).thenReturn(new DeepSeekReply(firstNode,"tool_calls"),answer("已提交成功"));
        var properties=new AgentProperties();properties.getAcademic().setPromptFile("");
        var agent=new SingleAgentService(model,academic,properties,mapper,new AcademicSkill(properties),policy,skill);var chats=new ConversationChatService(f.service(),agent,certificates);
        var request=new ConversationChatRequest(conversation,"实习需要证明");
        var result=chats.chat(chats.prepare(request,ConversationTestSupport.request(a.studentNo())),event->{});
        assertEquals(1,result.cards().size());assertTrue(result.cards().get(0).canConfirm());assertEquals(0,count("t_certificate_apply"));verify(analysis,never()).getSnapshot();
        long drafts=count("agent_certificate_draft"),messages=count("agent_conversation_message");
        reset(model);when(model.complete(any(),anyList(),anyString())).thenReturn(call(CertificateSkill.PREPARE,"{\"certificateType\":\"在校证明\",\"purpose\":\"就业\"}")).thenThrow(new ApiException(HttpStatus.GATEWAY_TIMEOUT,"模型超时"));
        assertThrows(ApiException.class,()->chats.chat(chats.prepare(request,ConversationTestSupport.request(a.studentNo())),event->{}));
        assertEquals(drafts,count("agent_certificate_draft"));assertEquals(messages,count("agent_conversation_message"));assertEquals(0,count("t_certificate_apply"));
    }
    @Test void streamedCardsArriveOnlyWithCommittedResultAndUseReadableDates() throws Exception {
        var model=mock(DeepSeekClient.class);var academic=mock(AcademicToolExecutor.class);var analysis=mock(AcademicAnalysisReadContext.class);
        when(analysis.studentNo()).thenReturn(a.studentNo());when(academic.beginRequest(any(AgentIdentityContext.class))).thenReturn(analysis);when(academic.definitions()).thenReturn(List.of());
        when(model.complete(any(),anyList(),anyString())).thenAnswer(new org.mockito.stubbing.Answer<DeepSeekReply>() {int n;
            public DeepSeekReply answer(org.mockito.invocation.InvocationOnMock call) {
                assertEquals(0,count("agent_certificate_draft"));assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return n++==0?AgentCertificateFlowTest.this.call(CertificateSkill.PREPARE,"{\"certificateType\":\"在校证明\",\"purpose\":\"实习\"}"):AgentCertificateFlowTest.this.answer("请查看卡片");
            }});
        var properties=new AgentProperties();properties.getAcademic().setPromptFile("");
        var agent=new SingleAgentService(model,academic,properties,mapper,new AcademicSkill(properties),null,skill);
        var jwt=new JwtUtil("0123456789abcdef0123456789abcdef","test",Duration.ofHours(1));
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new AgentChatController(new ConversationChatService(f.service(),agent,certificates)))
                .setControllerAdvice(new GlobalExceptionHandler()).addFilters(new AuthFilter(jwt,mapper)).build();
        var started=mvc.perform(post("/api/student/agent/chat/stream").header("Authorization","Bearer "+jwt.createToken(a.studentNo(),"student"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\":"+conversation+",\"message\":\"实习需要在校证明\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        started.getAsyncResult(5000);
        String body=mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        boolean resultSeen=false;
        for(String line:body.split("\n")) {
            var event=mapper.readTree(line);
            if("result".equals(event.path("type").asText())) {
                resultSeen=true;var card=event.path("data").path("cards").get(0);assertTrue(card.path("canConfirm").asBoolean());assertTrue(card.path("expiresAt").isTextual());
                assertEquals(1,count("agent_certificate_draft"));assertEquals(1,count("agent_certificate_card"));
            } else assertFalse(event.path("data").has("cards"));
        }
        assertTrue(resultSeen);assertEquals(0,count("t_certificate_apply"));
    }
    @Test void confirmationControllerRequiresJwtOwnerAndVersionNoIdentityFields() throws Exception {
        var draft=savedDraft("实习");var jwt=new JwtUtil("0123456789abcdef0123456789abcdef","test",Duration.ofHours(1));
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new AgentCertificateController(certificates,f.service())).setControllerAdvice(new GlobalExceptionHandler()).addFilters(new AuthFilter(jwt,mapper)).build();
        String path="/api/student/agent/certificate-drafts/"+draft.draftId()+"/confirm";
        String ta="Bearer "+jwt.createToken(a.studentNo(),"student"),tb="Bearer "+jwt.createToken(b.studentNo(),"student");
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1}")).andExpect(status().isUnauthorized());
        mvc.perform(post(path).header("Authorization",tb).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1}")).andExpect(status().isNotFound());
        mvc.perform(post(path).header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1,\"studentNo\":\"20260002\"}")).andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("待审核"));
        assertEquals(1,count("t_certificate_apply"));
    }
}