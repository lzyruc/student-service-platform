package com.college.student_service_platform.service;

import com.college.student_service_platform.agent.*;
import com.college.student_service_platform.dto.AgentConversationDtos.ChatResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import java.util.function.Consumer;

@Service
public class ConversationChatService {
    private final AgentConversationService conversations;
    private final SingleAgentService agent;
    private final AgentCertificateService certificates;
    public ConversationChatService(AgentConversationService conversations, SingleAgentService agent) {this(conversations,agent,null);}
    @org.springframework.beans.factory.annotation.Autowired
    public ConversationChatService(AgentConversationService conversations, SingleAgentService agent,
            @org.springframework.lang.Nullable AgentCertificateService certificates) {
        this.conversations=conversations;this.agent=agent;this.certificates=certificates;
    }
    public record Prepared(AgentConversationService.ChatInput input, AgentRequestContext requestContext) {
        public Prepared {
            if (!input.identity().equals(requestContext.identity())
                    || input.conversationId() != requestContext.conversation().conversationId()
                    || !input.agentRequest().message().equals(requestContext.currentMessage())
                    || !input.agentRequest().history().equals(requestContext.conversation().history())
                    || !input.agentRequest().summary().equals(requestContext.conversation().summary())
                    || !input.agentRequest().historyNotice().equals(requestContext.conversation().historyNotice()))
                throw new com.college.student_service_platform.common.ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "请求上下文与已验证会话不一致");
        }
    }
    /** Ownership and authentication are checked before any model call or streaming headers. */
    public Prepared prepare(ConversationChatRequest input, HttpServletRequest request) {
        long startedAt = System.nanoTime();
        var owned = conversations.prepareChat(request, input.conversationId(), input.message());
        return new Prepared(owned, agent.prepareRequest(owned, startedAt));
    }
    public ChatResult chat(Prepared prepared, Consumer<AgentExecutionEvent> events) {
        try {
            var response = agent.chat(prepared.requestContext(), events);
            if (certificates==null || !prepared.requestContext().certificates().used()) return conversations.saveExchange(prepared.input(),response);
            return conversations.saveExchange(prepared.input(),response,messageId -> certificates.saveCards(prepared.requestContext(),messageId));
        } catch (RuntimeException failure) {
            prepared.requestContext().fail();
            throw failure;
        }
    }
}
