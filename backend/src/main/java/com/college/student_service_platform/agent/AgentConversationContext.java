package com.college.student_service_platform.agent;

import java.util.List;

/** Immutable, owned conversation text. Persistence does not make its claims business facts. */
public record AgentConversationContext(long conversationId, List<AgentChatRequest.Turn> history,AgentHistorySummary summary,String historyNotice) {
    public AgentConversationContext(long id,List<AgentChatRequest.Turn> history){this(id,history,AgentHistorySummary.empty(),"");}
    public AgentConversationContext {
        if (conversationId <= 0) throw new IllegalArgumentException("缺少已验证归属的会话");
        history = List.copyOf(history);
        summary=summary==null?AgentHistorySummary.empty():summary;
        historyNotice=historyNotice==null?"":historyNotice;
    }
}
