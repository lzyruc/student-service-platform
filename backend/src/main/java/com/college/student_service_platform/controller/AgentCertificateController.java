package com.college.student_service_platform.controller;

import com.college.student_service_platform.common.Result;
import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import com.college.student_service_platform.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/student/agent")
public class AgentCertificateController {
    private final AgentCertificateService certificates;
    private final AgentConversationService conversations;
    public AgentCertificateController(AgentCertificateService certificates,AgentConversationService conversations) {
        this.certificates=certificates;this.conversations=conversations;
    }
    @GetMapping("/conversations/{id}/certificate-cards")
    public Result<List<MessageCards>> cards(@PathVariable long id,HttpServletRequest request) {
        return Result.success(certificates.conversationCards(id,conversations.currentIdentity(request)));
    }
    @GetMapping("/certificate-drafts/{id}")
    public Result<Card> draft(@PathVariable String id,HttpServletRequest request) {
        return Result.success(certificates.getDraft(id,conversations.currentIdentity(request)));
    }
    @PatchMapping("/certificate-drafts/{id}")
    public Result<Card> revise(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request) {
        if(body==null || !body.isObject())throw new IllegalArgumentException("修改内容不合法");
        var allowed=java.util.Set.of("expectedVersion","purpose","certificateType","startAt","endAt");
        for(var it=body.fieldNames();it.hasNext();)if(!allowed.contains(it.next()))throw new IllegalArgumentException("不接受学生身份或额外字段");
        if(!body.path("purpose").isTextual())throw new IllegalArgumentException("需要填写事由");
        for(String key:java.util.List.of("certificateType","startAt","endAt"))if(body.has(key)&&!body.path(key).isTextual())throw new IllegalArgumentException("类型和日期必须为文本");
        int version=version(body,body.size());
        return Result.success(certificates.revise(id,version,text(body,"certificateType"),body.path("purpose").asText(),text(body,"startAt"),text(body,"endAt"),conversations.currentIdentity(request)));
    }
    @PostMapping("/certificate-drafts/{id}/confirm")
    public Result<Card> confirm(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request) {
        return Result.success("申请已提交",certificates.confirm(id,version(body,1),conversations.currentIdentity(request)));
    }
    @GetMapping("/certificate-applications/{id}")
    public Result<Card> application(@PathVariable long id,HttpServletRequest request) {
        return Result.success(certificates.applicationCard(id,conversations.currentIdentity(request)));
    }
    private String text(JsonNode body,String key) {return body.has(key)?body.path(key).asText():null;}
    private int version(JsonNode body,int fields) {
        if (body==null || !body.isObject() || body.size()!=fields || !body.path("expectedVersion").isInt() || body.path("expectedVersion").asInt()<1) throw new IllegalArgumentException("需要当前草稿版本，不接受学生身份或额外字段");
        return body.path("expectedVersion").asInt();
    }
}
