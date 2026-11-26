package com.college.student_service_platform.service;

import com.college.student_service_platform.agent.*;
import com.college.student_service_platform.agent.academic.AcademicSkill;
import com.college.student_service_platform.entity.AgentConversationMessage;
import com.college.student_service_platform.repository.AgentConversationRepository;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import java.time.LocalDateTime;
import java.util.*;

/** Immutable DB snapshot -> optional out-of-transaction summary -> bounded model context. */
@Service
public class ConversationHistoryService {
    private static final Logger log=LoggerFactory.getLogger(ConversationHistoryService.class);
    private final AgentConversationRepository repository;
    private final TransactionTemplate transactions;
    private final AgentProperties.Context config;
    private final DeepSeekClient model;
    private final ObjectMapper mapper;
    private final String instructions;
    public ConversationHistoryService(AgentConversationRepository repository,PlatformTransactionManager manager,
                                      AgentProperties properties,DeepSeekClient model,ObjectMapper mapper) {
        properties.validate();this.repository=repository;this.model=model;config=properties.getContext();
        this.mapper=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        transactions=new TransactionTemplate(manager);transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        instructions=AcademicSkill.loadPrompt("","","/agent/conversation-summary.md","# Conversation Summary");
    }
    public record Snapshot(long conversationId,long studentId,long lastMessageId,AgentHistorySummary summary,
                           List<AgentConversationMessage> recent,List<AgentConversationMessage> prefix,
                           Map<Long,List<AgentChatRequest.ResourceRef>> resources,long uncoveredCount) { }
    private static class SummaryFailure extends RuntimeException {
        final String code;SummaryFailure(String code){this.code=code;}
    }
    private record Pair(AgentConversationMessage user,AgentConversationMessage assistant) { }
    /** Called while holding the existing owned conversation lock, before any network work. */
    public Snapshot capture(long id,long studentId,long lastMessageId) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("历史快照必须在会话事务中读取");
        if(repository.findOwned(id,studentId,true).isEmpty())throw new IllegalStateException("会话归属未验证");
        var summary=repository.summaryOwned(id,studentId).orElse(AgentHistorySummary.empty());
        var recent=repository.uncoveredRecent(id,summary.coveredMessageId(),lastMessageId,ConversationContextBudget.MAX_SCANNED_MESSAGES);
        var pairs=pairs(recent,false);
        long before=pairs.isEmpty()?lastMessageId+1:pairs.get(Math.max(0,pairs.size()-config.getRecentRounds())).user().id();
        var prefix=repository.uncoveredPrefix(id,summary.coveredMessageId(),before,config.getMaxBatchRounds()*2);
        var ids=new LinkedHashSet<Long>();recent.forEach(r->ids.add(r.id()));prefix.forEach(r->ids.add(r.id()));
        Map<Long,List<AgentChatRequest.ResourceRef>> refs=new HashMap<>();
        for(var ref:repository.historicalRefs(id,studentId,List.copyOf(ids))) {
            var values=refs.computeIfAbsent(ref.messageId(),k->new ArrayList<>());
            if(values.size()<8)values.add(new AgentChatRequest.ResourceRef(ref.kind(),ref.resourceId(),ref.version()));
        }
        Map<Long,List<AgentChatRequest.ResourceRef>> immutable=new HashMap<>();refs.forEach((k,v)->immutable.put(k,List.copyOf(v)));
        return new Snapshot(id,studentId,lastMessageId,summary,List.copyOf(recent),List.copyOf(prefix),Map.copyOf(immutable),
                repository.uncoveredCount(id,summary.coveredMessageId(),lastMessageId));
    }
    /** Every request attempts at most one summary. Never receives this request's unsaved intentions. */
    public AgentChatRequest compose(Snapshot snapshot,String question) {
        new AgentChatRequest(question,List.of());
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("摘要模型不能在数据库事务中调用");
        var summary=snapshot.summary();var eligible=pairs(snapshot.prefix(),true);
        long before=AgentPromptBuilder.currentContent(mapper,question).length()+(summary.text().isBlank()?0:AgentPromptBuilder.summaryContent(mapper,summary).length())
                +snapshot.recent().stream().mapToLong(r->AgentPromptBuilder.historyContent(mapper,r.content(),r.createdAt(),snapshot.resources().getOrDefault(r.id(),List.of())).length()).sum();
        String trigger="none",failure="none";long elapsed=0,coveredMessages=0;boolean attempted=false;
        if(config.isEnabled() && !eligible.isEmpty()) {
            if(before>=config.getCompressionThresholdChars())trigger="character_budget";
            else if(snapshot.uncoveredCount()>ConversationContextBudget.MAX_MESSAGES)trigger="round_budget";
            else if(eligible.size()>=config.getMinNewRounds())trigger="new_rounds";
        }
        if(!"none".equals(trigger)) {
            var delta=new ArrayList<Pair>();
            for(var pair:eligible) {
                delta.add(pair);
                if(summaryMessages(summary,delta,snapshot.resources()).toString().length()>config.getMaxSummaryInputChars()) {delta.remove(delta.size()-1);break;}
            }
            if(delta.isEmpty())failure="oversized_source_pair";
            else {
                long started=System.nanoTime();
                try {
                    if(model==null)throw new IllegalStateException("summary_model_unavailable");
                    attempted=true;var reply=model.summarize(summaryMessages(summary,delta,snapshot.resources()));
                    if(System.nanoTime()-started>config.getSummaryTimeout().toNanos())throw new com.college.student_service_platform.common.ApiException(org.springframework.http.HttpStatus.GATEWAY_TIMEOUT,"摘要超过时间预算");
                    if(reply==null || !"stop".equals(reply.finishReason()) || reply.message().has("tool_calls"))throw new SummaryFailure("invalid_summary_protocol");
                    var node=mapper.readTree(reply.message().path("content").asText());
                    if(node==null || !node.isObject() || node.size()!=1 || !node.path("summary").isTextual())throw new SummaryFailure("invalid_summary_schema");
                    if(node.path("summary").asText().isBlank())throw new SummaryFailure("empty_summary");
                    if(node.path("summary").asText().length()>config.getMaxSummaryChars())throw new SummaryFailure("summary_too_long");
                    var next=new AgentHistorySummary(node.path("summary").asText(),delta.get(delta.size()-1).assistant().id(),summary.version()+1,LocalDateTime.now());
                    if(commit(snapshot,next)) {summary=next;coveredMessages=delta.size()*2L;}
                    else failure="stale_or_deleted";
                } catch(Exception e) {
                    failure=e instanceof SummaryFailure invalid?invalid.code:e instanceof com.college.student_service_platform.common.ApiException api && api.getStatus().value()==504?"summary_timeout":e.getClass().getSimpleName();
                }
                elapsed=(System.nanoTime()-started)/1_000_000;
            }
        }
        var selected=fit(snapshot,summary,question,coveredMessages);
        long after=contextChars(selected);
        log.info("agent_context attempted={} compressed={} trigger={} failure={} covered={} version={} raw_rounds={} chars_before={} chars_after={} summary_ms={} degraded={}",
                attempted,coveredMessages>0,trigger,failure,summary.coveredMessageId(),summary.version(),selected.history().size()/2,before,after,elapsed,!selected.historyNotice().isBlank());
        return selected;
    }
    private boolean commit(Snapshot snapshot,AgentHistorySummary next) {
        return Boolean.TRUE.equals(transactions.execute(tx->{
            if(repository.findOwned(snapshot.conversationId(),snapshot.studentId(),true).isEmpty() || !repository.isStudentActive(snapshot.studentId()))return false;
            var current=repository.summaryOwned(snapshot.conversationId(),snapshot.studentId()).orElse(AgentHistorySummary.empty());
            if(current.version()!=snapshot.summary().version() || current.coveredMessageId()!=snapshot.summary().coveredMessageId())return false;
            return repository.updateSummary(snapshot.conversationId(),snapshot.studentId(),current,next);
        }));
    }
    private ArrayNode summaryMessages(AgentHistorySummary old,List<Pair> pairs,Map<Long,List<AgentChatRequest.ResourceRef>> refs) {
        var messages=mapper.createArrayNode();messages.addObject().put("role","system").put("content",instructions+"\n摘要正文上限："+config.getMaxSummaryChars()+"字符。");
        var body=mapper.createObjectNode().put("sourceTimeZone","Asia/Shanghai");
        body.putObject("old_summary").put("text",old.text()).put("coveredMessageId",old.coveredMessageId()).put("version",old.version());
        var delta=body.putArray("new_complete_turns");
        for(var pair:pairs) {
            var turn=delta.addObject();
            for(var row:List.of(pair.user(),pair.assistant())) {
                var item=turn.putObject(row.role().toLowerCase()).put("messageId",row.id()).put("text",row.content()).put("messageTimeAsiaShanghai",row.createdAt().toString());
                if(refs.containsKey(row.id()))item.set("historicalResourceReferences",mapper.valueToTree(refs.get(row.id())));
            }
        }
        messages.addObject().put("role","user").put("content",body.toString());return messages;
    }
    private AgentChatRequest fit(Snapshot snapshot,AgentHistorySummary summary,String question,long coveredMessages) {
        var rows=snapshot.recent().stream().filter(r->r.id()>summary.coveredMessageId()).toList();var pairs=pairs(rows,false);
        var turns=new ArrayList<AgentChatRequest.Turn>();
        // Reserve the availability notice; whole pairs are omitted rather than cutting their protocol/text in half.
        long chars=AgentPromptBuilder.currentContent(mapper,question).length()+300+(summary.text().isBlank()?0:AgentPromptBuilder.summaryContent(mapper,summary).length());
        for(int i=pairs.size()-1;i>=0;i--) {
            var pair=pairs.get(i);AgentChatRequest.Turn user,assistant;
            try {user=turn(pair.user(),snapshot.resources());assistant=turn(pair.assistant(),snapshot.resources());}
            catch(IllegalArgumentException oversized) {continue;}
            long added=AgentPromptBuilder.historyContent(mapper,user).length()+AgentPromptBuilder.historyContent(mapper,assistant).length();
            if(chars+added>config.getMaxContextChars() || turns.size()+2>ConversationContextBudget.MAX_MESSAGES)break;
            turns.add(0,assistant);turns.add(0,user);chars+=added;
        }
        String notice=snapshot.uncoveredCount()-coveredMessages>turns.size()?"部分未摘要历史因字符预算、超长内容或不完整轮次暂未载入；不要猜测省略内容，必要时查询本人业务或追问。":"";
        return new AgentChatRequest(question,turns,summary,notice);
    }
    private AgentChatRequest.Turn turn(AgentConversationMessage row,Map<Long,List<AgentChatRequest.ResourceRef>> refs) {
        return new AgentChatRequest.Turn(row.role().toLowerCase(),row.content(),row.createdAt(),refs.getOrDefault(row.id(),List.of()));
    }
    public long contextChars(AgentChatRequest input) {
        return AgentPromptBuilder.currentContent(mapper,input.message()).length()+input.history().stream().mapToLong(t->AgentPromptBuilder.historyContent(mapper,t).length()).sum()
                +(input.summary().text().isBlank()?0:AgentPromptBuilder.summaryContent(mapper,input.summary()).length())+(input.historyNotice().isBlank()?0:AgentPromptBuilder.noticeContent(input.historyNotice()).length());
    }
    private List<Pair> pairs(List<AgentConversationMessage> rows,boolean strictPrefix) {
        var out=new ArrayList<Pair>();
        if(strictPrefix) {
            for(int i=0;i+1<rows.size();i+=2) {
                if(!isPair(rows.get(i),rows.get(i+1)))break;out.add(new Pair(rows.get(i),rows.get(i+1)));
            }
        } else {
            for(int i=rows.size()-1;i>0;i--)if(isPair(rows.get(i-1),rows.get(i))) {out.add(0,new Pair(rows.get(i-1),rows.get(i)));i--;}
        }
        return out;
    }
    private boolean isPair(AgentConversationMessage user,AgentConversationMessage assistant) {
        return "USER".equals(user.role()) && "ASSISTANT".equals(assistant.role()) && user.content()!=null && !user.content().isBlank()
                && assistant.content()!=null && !assistant.content().isBlank();
    }
}
