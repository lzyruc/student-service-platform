package com.college.student_service_platform.service;

import com.college.student_service_platform.agent.*;
import com.college.student_service_platform.common.ApiException;
import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import com.college.student_service_platform.dto.CertificateApplyItem;
import com.college.student_service_platform.repository.AgentConversationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.nio.file.Files;
import java.util.*;

@Service
public class AgentCertificateService {
    private final JdbcTemplate jdbc;
    private final CertificateApplyService applications;
    private final FileService files;
    private final AgentConversationRepository conversations;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    public AgentCertificateService(JdbcTemplate jdbc, CertificateApplyService applications, FileService files,
                                   AgentConversationRepository conversations, ObjectMapper mapper, PlatformTransactionManager manager) {
        this.jdbc=jdbc;this.applications=applications;this.files=files;this.conversations=conversations;this.mapper=mapper;
        transactions=new TransactionTemplate(manager);transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    private record Draft(String id,long studentId,long conversationId,String purpose,Profile profile,int version,String status,Long applicationId,LocalDateTime expiresAt,String certificateType,String startAt,String endAt) { }
    private void ownedConversation(long id, AgentIdentityContext identity, boolean lock) {
        applications.enrollmentProfile(identity);
        if (conversations.findOwned(id,identity.studentId(),lock).isEmpty()) throw missing("会话不存在或无权访问");
    }
    private Draft ownedDraft(String id, AgentIdentityContext identity, boolean lock) {
        try { if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException(); }
        catch (RuntimeException e) { throw missing("草稿不存在或无权访问"); }
        return jdbc.query("SELECT * FROM agent_certificate_draft WHERE id = ? AND student_id = ?"+(lock?" FOR UPDATE":""), (rs,n) -> {
            long applicationId=rs.getLong("application_id");Long value=rs.wasNull()?null:applicationId;
            return new Draft(rs.getString("id"),rs.getLong("student_id"),rs.getLong("conversation_id"),rs.getString("purpose"),readProfile(rs.getString("profile_json")),
                    rs.getInt("content_version"),rs.getString("draft_status"),value,rs.getTimestamp("expires_at").toLocalDateTime(),rs.getString("certificate_type"),dateText(rs.getDate("start_at")),dateText(rs.getDate("end_at")));
        },id,identity.studentId()).stream().findFirst().orElseThrow(()->missing("草稿不存在或无权访问"));
    }
    private void requireEditable(Draft draft, Integer version) {
        if (version==null || version!=draft.version()) throw new ApiException(HttpStatus.CONFLICT,"草稿已更新，请刷新后重新确认");
        if (!"READY".equals(draft.status())) throw new ApiException(HttpStatus.CONFLICT,"草稿已提交，不能修改");
        if (!draft.expiresAt().isAfter(LocalDateTime.now())) throw new ApiException(HttpStatus.CONFLICT,"草稿已过期，请重新准备申请");
    }
    public Output prepare(AgentRequestContext context,String value,String draftId,Integer expectedVersion) {
        return prepare(context,"在校证明",value,"","",draftId,expectedVersion);
    }
    public Output prepare(AgentRequestContext context,String type,String value,String startAt,String endAt,String draftId,Integer expectedVersion) {
        var identity=context.identity();long conversationId=context.conversation().conversationId();
        ownedConversation(conversationId,identity,false);var profile=applications.enrollmentProfile(identity);
        if (profile.studentName()==null || profile.studentName().isBlank()) return new Output("MISSING_DATA","请先完善学生档案中的姓名。",List.of());
        if (type==null || type.isBlank()) return new Output("NEEDS_INPUT","你要办理在校证明、请假条，还是用章申请？",List.of());
        Draft edited=null;
        if (draftId!=null) {
            edited=ownedDraft(draftId,identity,false);
            if (edited.conversationId()!=conversationId) throw missing("草稿不属于当前会话");
            requireEditable(edited,expectedVersion);
            Integer alternatives=jdbc.queryForObject("SELECT COUNT(*) FROM agent_certificate_draft WHERE student_id=? AND conversation_id=? AND certificate_type=? AND draft_status='READY' AND expires_at>?",
                    Integer.class,identity.studentId(),conversationId,edited.certificateType(),LocalDateTime.now());
            if(alternatives!=null && alternatives>1 && !context.currentMessage().contains(edited.id()))
                return new Output("NEEDS_INPUT","当前有多份同类型草稿，请在要修改的草稿卡片上点击“修改申请”，以确认具体对象。",List.of());
            if (value==null) value=edited.purpose();
            if (type.equals(edited.certificateType())) {
                if (startAt==null)startAt=edited.startAt();if(endAt==null)endAt=edited.endAt();
            }
        }
        var missing=new ArrayList<String>();
        if(value==null || value.isBlank())missing.add("在校证明".equals(type)?"用途":"事由");
        if("请假条".equals(type)) {
            if(startAt==null || startAt.isBlank())missing.add("开始日期");if(endAt==null || endAt.isBlank())missing.add("结束日期");
        }
        if(!missing.isEmpty())return new Output("NEEDS_INPUT","请补充"+type+"的"+String.join("、",missing)+(missing.stream().anyMatch(t->t.contains("日期"))?"（YYYY-MM-DD）":"")+"。",List.of());
        Content content=CertificateApplyService.validateAgentContent(type,value,startAt,endAt);
        Proposal proposal;
        if(edited!=null)proposal=new Proposal(edited.id(),expectedVersion,content.purpose(),profile,type,content.startAt(),content.endAt());
        else {
            var previous=context.certificates().proposals().stream().filter(v->v.certificateType().equals(type) && v.purpose().equals(content.purpose()) && v.startAt().equals(content.startAt()) && v.endAt().equals(content.endAt())).findFirst().orElse(null);
            if(previous==null) {
                var reusable=jdbc.query("SELECT id FROM agent_certificate_draft WHERE student_id = ? AND conversation_id = ? AND certificate_type = ? AND purpose = ? AND draft_status = 'READY' AND expires_at > ? ORDER BY created_at DESC",
                        (rs,n)->rs.getString("id"),identity.studentId(),conversationId,type,content.purpose(),LocalDateTime.now());
                for(String id:reusable) {
                    var existing=ownedDraft(id,identity,false);
                    if(!existing.purpose().equals(content.purpose()) || !existing.startAt().equals(content.startAt()) || !existing.endAt().equals(content.endAt()))continue;
                    if(existing.profile().equals(profile)) {
                        context.certificates().preparedReference(new Ref("DRAFT",existing.id(),existing.version()));
                        return new Output("READY_FOR_CONFIRMATION",type+"草稿已准备好，请核对卡片后点击“确认提交”。",List.of(summary(draftCard(existing,null,identity))));
                    }
                    previous=new Proposal(existing.id(),existing.version(),content.purpose(),profile,type,content.startAt(),content.endAt());break;
                }
            }
            proposal=new Proposal(previous==null?UUID.randomUUID().toString():previous.id(),previous==null?null:previous.expectedVersion(),content.purpose(),profile,type,content.startAt(),content.endAt());
        }
        context.certificates().propose(proposal);int next=proposal.expectedVersion()==null?1:proposal.expectedVersion()+1;
        context.certificates().preparedReference(new Ref("DRAFT",proposal.id(),next));
        return new Output("READY_FOR_CONFIRMATION",type+"草稿已准备好，请核对卡片后点击“确认提交”。",List.of(
                new Summary("DRAFT",proposal.id(),next,content.purpose(),"待确认，尚未提交",false,type,content.startAt(),content.endAt())));
    }
    public Output list(AgentRequestContext context) {return list(context,null);}
    public Output list(AgentRequestContext context,String type) {
        ownedConversation(context.conversation().conversationId(),context.identity(),false);
        List<Summary> items=new ArrayList<>();
        for (var item:applications.listApplicationsForStudent(context.identity(),type)) {
            var card=applicationCard(item.getId(),context.identity());
            context.certificates().reference(new Ref("APPLICATION",item.getId().toString(),null));items.add(summary(card));
        }
        var draftArgs=new ArrayList<Object>();draftArgs.add(context.identity().studentId());draftArgs.add(context.conversation().conversationId());if(type!=null)draftArgs.add(type);
        var drafts=jdbc.query("SELECT id FROM agent_certificate_draft WHERE student_id = ? AND conversation_id = ? AND draft_status = 'READY'"+(type==null?"":" AND certificate_type = ?")+" ORDER BY created_at DESC LIMIT 10",
                (rs,n)->rs.getString("id"),draftArgs.toArray());
        for (String id:drafts) {
            var card=draftCard(ownedDraft(id,context.identity(),false),null,context.identity());
            if(type!=null && !type.equals(card.certificateType()))continue;
            context.certificates().reference(new Ref("DRAFT",id,card.version()));items.add(summary(card));
        }
        return new Output(items.isEmpty()?"EMPTY":"OK",items.isEmpty()?"目前没有符合条件的申请或待确认草稿。":"已查询到你的申请，请查看卡片中的最新状态。",List.copyOf(items));
    }
    public Output detail(AgentRequestContext context,long applicationId) {
        ownedConversation(context.conversation().conversationId(),context.identity(),false);
        var card=applicationCard(applicationId,context.identity());
        context.certificates().reference(new Ref("APPLICATION",Long.toString(applicationId),null));
        return new Output("OK","申请 "+applicationId+" 当前状态："+card.status()+"。"+(card.fileAvailable()?"可通过卡片下载办理文件。":""),List.of(summary(card)));
    }
    public Output draftDetail(AgentRequestContext context,String draftId) {
        long conversationId=context.conversation().conversationId();ownedConversation(conversationId,context.identity(),false);
        var row=ownedDraft(draftId,context.identity(),false);
        if(row.conversationId()!=conversationId)throw missing("草稿不属于当前会话");
        var card=draftCard(row,null,context.identity());
        context.certificates().reference(new Ref("DRAFT",draftId,card.version()));
        return new Output("OK","已读取该草稿的最新内容与状态。",List.of(summary(card)));
    }
    private Summary summary(Card card) {
        return new Summary(card.kind(),"APPLICATION".equals(card.kind())?String.valueOf(card.applicationId()):card.draftId(),card.version(),card.purpose(),card.status(),card.fileAvailable(),card.certificateType(),card.startAt(),card.endAt());
    }
    /** Called inside the same short transaction that appends the USER/ASSISTANT exchange. */
    public List<Card> saveCards(AgentRequestContext context,long messageId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("卡片必须与会话结果在同一事务保存");
        var identity=context.identity();long conversationId=context.conversation().conversationId();
        ownedConversation(conversationId,identity,true);
        for (var proposal:context.certificates().proposals()) {
            var now=LocalDateTime.now();
            if (proposal.expectedVersion()==null) {
                jdbc.update("INSERT INTO agent_certificate_draft (id,student_id,conversation_id,purpose,profile_json,certificate_type,start_at,end_at,content_version,draft_status,application_id,expires_at,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,1,'READY',NULL,?,?,?)",
                        proposal.id(),identity.studentId(),conversationId,proposal.purpose(),writeProfile(proposal.profile()),proposal.certificateType(),sqlDate(proposal.startAt()),sqlDate(proposal.endAt()),now.plusHours(24),now,now);
            } else {
                var existing=ownedDraft(proposal.id(),identity,true);
                if (existing.conversationId()!=conversationId) throw missing("草稿不属于当前会话");
                requireEditable(existing,proposal.expectedVersion());
                updateContent(existing,new Content(proposal.certificateType(),proposal.purpose(),proposal.startAt(),proposal.endAt()),proposal.profile());
            }
        }
        List<Card> cards=new ArrayList<>();
        for (var ref:context.certificates().references()) {
            // A reused pending draft can be confirmed while the model is running. Reject a stale preview.
            if (context.certificates().hasPreparation()) requireEditable(ownedDraft(ref.id(),identity,true),ref.version());
            var card=resolve(ref,identity);
            jdbc.update("INSERT INTO agent_certificate_card (student_id,conversation_id,message_id,card_kind,resource_id,content_version) VALUES (?,?,?,?,?,?)",
                    identity.studentId(),conversationId,messageId,ref.kind(),ref.id(),ref.version());
            cards.add(card);
        }
        return List.copyOf(cards);
    }
    private void updateContent(Draft draft,Content content,Profile profile) {
        jdbc.update("UPDATE agent_certificate_draft SET purpose = ?, profile_json = ?, certificate_type = ?, start_at = ?, end_at = ?, content_version = content_version+1, expires_at = ?, updated_at = ? WHERE id = ?",
                content.purpose(),writeProfile(profile),content.certificateType(),sqlDate(content.startAt()),sqlDate(content.endAt()),LocalDateTime.now().plusHours(24),LocalDateTime.now(),draft.id());
    }
    public Card getDraft(String id,AgentIdentityContext identity) {
        var draft=ownedDraft(id,identity,false);ownedConversation(draft.conversationId(),identity,false);
        return draftCard(draft,null,identity);
    }
    public Card revise(String id,int version,String purpose,AgentIdentityContext identity) {return revise(id,version,null,purpose,null,null,identity);}
    public Card revise(String id,int version,String type,String purpose,String startAt,String endAt,AgentIdentityContext identity) {
        return transactions.execute(tx->{
            var row=ownedDraft(id,identity,false);ownedConversation(row.conversationId(),identity,true);row=ownedDraft(id,identity,true);requireEditable(row,version);
            Content content=CertificateApplyService.validateAgentContent(type==null?row.certificateType():type,purpose,
                    startAt==null?row.startAt():startAt,endAt==null?row.endAt():endAt);
            updateContent(row,content,applications.enrollmentProfile(identity));
            jdbc.update("UPDATE agent_certificate_card SET content_version = ? WHERE student_id = ? AND card_kind = 'DRAFT' AND resource_id = ? AND content_version = ?",version+1,identity.studentId(),id,version);
            return draftCard(ownedDraft(id,identity,false),null,identity);
        });
    }
    /** This is deliberately NOT a model Tool. Only the authenticated confirmation endpoint calls it. */
    public Card confirm(String id,int version,AgentIdentityContext identity) {
        return transactions.execute(tx->{
            var row=ownedDraft(id,identity,false);ownedConversation(row.conversationId(),identity,true);
            row=ownedDraft(id,identity,true);
            if (version!=row.version()) throw new ApiException(HttpStatus.CONFLICT,"草稿已更新，请刷新后重新确认");
            if ("SUBMITTED".equals(row.status())) return draftCard(row,null,identity);
            requireEditable(row,version);
            jdbc.queryForList("SELECT id FROM t_student WHERE id = ? AND student_no = ? FOR UPDATE",identity.studentId(),identity.studentNo());
            if (!row.profile().equals(applications.enrollmentProfile(identity)))
                throw new ApiException(HttpStatus.CONFLICT,"学生档案已更新，请修改用途或重新准备草稿以核对最新资料");
            Long applicationId=applications.submitApplicationForStudent(identity,row.certificateType(),row.purpose(),row.startAt(),row.endAt());
            jdbc.update("UPDATE agent_certificate_draft SET draft_status = 'SUBMITTED', application_id = ?, updated_at = ? WHERE id = ?",
                    applicationId,LocalDateTime.now(),id);
            return draftCard(ownedDraft(id,identity,false),null,identity);
        });
    }
    public List<MessageCards> conversationCards(long conversationId,AgentIdentityContext identity) {
        ownedConversation(conversationId,identity,false);
        var rows=jdbc.query("SELECT message_id,card_kind,resource_id,content_version FROM agent_certificate_card WHERE conversation_id = ? AND student_id = ? ORDER BY id",
                (rs,n)->new Object[]{rs.getLong("message_id"),new Ref(rs.getString("card_kind"),rs.getString("resource_id"),(Integer)rs.getObject("content_version"))},conversationId,identity.studentId());
        Map<Long,List<Card>> grouped=new LinkedHashMap<>();
        for (Object[] row:rows) {
            try {grouped.computeIfAbsent((Long)row[0],k->new ArrayList<>()).add(resolve((Ref)row[1],identity));}
            catch (ApiException e) {if (e.getStatus()!=HttpStatus.NOT_FOUND) throw e;}
        }
        return grouped.entrySet().stream().map(e->new MessageCards(e.getKey(),List.copyOf(e.getValue()))).toList();
    }
    private Card resolve(Ref ref,AgentIdentityContext identity) {
        return "DRAFT".equals(ref.kind())?draftCard(ownedDraft(ref.id(),identity,false),ref.version(),identity):applicationCard(Long.parseLong(ref.id()),identity);
    }
    private Card draftCard(Draft draft,Integer cardVersion,AgentIdentityContext identity) {
        if ("SUBMITTED".equals(draft.status())) {
            var c=applicationCard(draft.applicationId(),identity);
            return new Card("APPLICATION",draft.id(),draft.version(),c.applicationId(),c.certificateType(),c.purpose(),c.status(),
                    c.studentName(),c.studentNo(),c.major(),c.grade(),false,c.fileAvailable(),c.downloadPath(),c.opinion(),draft.expiresAt(),c.startAt(),c.endAt());
        }
        var p=draft.profile();
        boolean current=cardVersion==null || cardVersion==draft.version(),valid=draft.expiresAt().isAfter(LocalDateTime.now());
        return new Card("DRAFT",draft.id(),cardVersion==null?draft.version():cardVersion,null,draft.certificateType(),draft.purpose(),
                !current?"草稿已更新":valid?"待确认":"已过期",p.studentName(),p.studentNo(),p.major(),p.grade(),current&&valid,false,null,null,draft.expiresAt(),draft.startAt(),draft.endAt());
    }
    public Card applicationCard(Long id,AgentIdentityContext identity) {
        CertificateApplyItem a=applications.applicationDetailForStudent(id,identity).getApply();
        var p=applications.enrollmentProfile(identity);boolean available=false;
        if ("已通过".equals(a.getApplyStatus()) && a.getFileId()!=null) {
            try {
                var file=files.getFileById(a.getFileId());files.assertCanDownload(a.getFileId(),identity.studentNo(),false);
                var path=files.getFilePath(file);available=Files.isRegularFile(path) && Files.isReadable(path);
            } catch (org.springframework.dao.EmptyResultDataAccessException | IllegalArgumentException e) {available=false;}
        }
        String purpose=a.getExtraData(),startAt="",endAt="";
        try {var extra=mapper.readTree(purpose);purpose=extra.path("reason").asText(purpose);startAt=extra.path("startAt").asText("");endAt=extra.path("endAt").asText("");} catch (Exception ignored) { }
        return new Card("APPLICATION",null,null,a.getId(),a.getCertificateType(),purpose,a.getApplyStatus(),p.studentName(),p.studentNo(),p.major(),p.grade(),false,
                available,available?"/api/file/download/"+a.getFileId():null,a.getLastOpinion(),null,startAt,endAt);
    }
    private static String dateText(java.sql.Date value) {return value==null?"":value.toLocalDate().toString();}
    private static java.sql.Date sqlDate(String value) {return value==null || value.isBlank()?null:java.sql.Date.valueOf(value);}
    private String writeProfile(Profile profile) {
        try {return mapper.writeValueAsString(profile);} catch (java.io.IOException e) {throw new IllegalStateException("档案保存失败",e);}
    }
    private Profile readProfile(String json) {
        try {return mapper.readValue(json,Profile.class);} catch (java.io.IOException e) {throw new IllegalStateException("档案读取失败",e);}
    }
    private ApiException missing(String message) {return new ApiException(HttpStatus.NOT_FOUND,message);}
}