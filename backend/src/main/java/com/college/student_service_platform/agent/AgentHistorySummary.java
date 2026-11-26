package com.college.student_service_platform.agent;

import java.time.LocalDateTime;
/** Historical reference, never current business evidence or a conversation message. */
public record AgentHistorySummary(String text,long coveredMessageId,long version,LocalDateTime updatedAt) {
    public static AgentHistorySummary empty() {return new AgentHistorySummary("",0,0,null);}
    public AgentHistorySummary {
        if(updatedAt!=null)updatedAt=updatedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if(text==null || text.length()>3000 || coveredMessageId<0 || version<0)throw new IllegalArgumentException("摘要元数据不合法");
    }
}
