package com.college.student_service_platform.agent;

import com.college.student_service_platform.agent.academic.AcademicToolExecutor;
import com.college.student_service_platform.agent.policy.PolicySkill;
import org.springframework.beans.factory.annotation.Autowired;
import com.college.student_service_platform.agent.academic.AcademicSkill;
import com.college.student_service_platform.agent.academic.AcademicToolResult;
import com.college.student_service_platform.common.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Consumer;
import com.college.student_service_platform.service.AgentConversationService;
import com.college.student_service_platform.agent.academic.AcademicToolDtos;

/** One Agent with Academic, Policy and Certificate skills. All mutable state is local to this HTTP request. */
@Service
public class SingleAgentService {
    private final DeepSeekClient model;
    private final AcademicToolExecutor tools;
    private final AgentProperties properties;
    private final ObjectMapper mapper;
    private final AcademicSkill skill;
    private final PolicySkill policy;
    private final com.college.student_service_platform.agent.certificate.CertificateSkill certificates;

    public SingleAgentService(DeepSeekClient model, AcademicToolExecutor tools, AgentProperties properties, ObjectMapper mapper, AcademicSkill skill) {
        this(model, tools, properties, mapper, skill, null);
    }

    public SingleAgentService(DeepSeekClient model, AcademicToolExecutor tools, AgentProperties properties,
                              ObjectMapper mapper, AcademicSkill skill, PolicySkill policy) {this(model,tools,properties,mapper,skill,policy,null);}
    @Autowired
    public SingleAgentService(DeepSeekClient model, AcademicToolExecutor tools, AgentProperties properties,
                              ObjectMapper mapper, AcademicSkill skill, PolicySkill policy,
                              @org.springframework.lang.Nullable com.college.student_service_platform.agent.certificate.CertificateSkill certificates) {
        properties.validate();
        this.model = model;
        this.tools = tools;
        this.properties = properties;
        this.mapper = mapper;
        this.skill = skill;
        this.policy = policy;
        this.certificates=certificates;
    }

    /** Capture one owned identity and a fresh lazy business context before streaming/queueing. */
    public AgentRequestContext prepareRequest(AgentConversationService.ChatInput owned, long startedAtNanos) {
        return new AgentRequestContext(owned.identity(), new AgentConversationContext(owned.conversationId(), owned.agentRequest().history(),owned.agentRequest().summary(),owned.agentRequest().historyNotice()),
                owned.agentRequest().message(), tools.beginRequest(owned.identity()), startedAtNanos, properties.getRequestTimeout(),
                properties.getMaxToolRounds(), properties.getMaxToolCalls());
    }

    public AgentChatResponse chat(AgentRequestContext context, Consumer<AgentExecutionEvent> events) {
        context.beginExecution();
        try {
            var response = run(context, events);
            context.succeed(); return response;
        } catch (RuntimeException failure) {
            context.fail(); throw failure;
        }
    }
    private AgentChatResponse run(AgentRequestContext context, Consumer<AgentExecutionEvent> events) {
        events.accept(AgentExecutionEvent.progress("identity", "验证学生身份", "done", "仅处理当前登录学生事项"));
        String instructions = """
                # Student Service Agent
                你是校园助手，根据当前问题与历史指代选择已注册的业务工具，可按需组合。
                Academic Skill 的规则只适用于学业问题；其他已注册 Skill 的办理或查询不能被当成学业分析。
                当前问题缺少信息时使用相应业务工具获取缺字段说明，不因缺少学业证据把办理请求拒绝或归为未接入。
                最终直接回答问题，不介绍路由过程或罗列能力。
                """ + "\n" + skill.instructions();
        if(policy!=null)instructions+="\nPolicy Skill：政策、休复学规定、考试纪律和校历使用 search_policy_documents，不需要成绩单。\n"+policy.instructions();
        if(certificates!=null)instructions+="\nCertificate Skill：准备在校证明、请假条、用章申请草稿，学生点击确认后由后端提交，不需要成绩单。\n"+certificates.instructions();
        boolean routeCorrectionUsed=false;int modelPass=0;
        ArrayNode messages = AgentPromptBuilder.build(mapper, instructions, context);
        var definitions = new java.util.ArrayList<>(tools.definitions());
        if (policy != null) definitions.add(policy.definition());
        if (certificates!=null) definitions.addAll(certificates.definitions());
        while (true) {
            context.checkDeadline();
            boolean limitReached = context.limitReached();
            // Scope refusals need no student data. Evidence is still required for academic conclusions.
            String choice = limitReached ? "none" : "auto";
            String modelId = "model-" + (++modelPass);
            String modelLabel = context.toolRounds() == 0 ? (routeCorrectionUsed?"重新选择办理或查询工具":"理解问题并选择技能") : "整理工具结果";
            events.accept(AgentExecutionEvent.progress(modelId, modelLabel, "running", "正在等待模型响应"));
            DeepSeekReply reply = model.complete(messages, definitions, choice);
            events.accept(AgentExecutionEvent.progress(modelId, modelLabel, "done", "已收到模型响应"));
            context.checkDeadline();
            ObjectNode assistant = reply.message();
            JsonNode requested = assistant.path("tool_calls");
            if (!requested.isArray() || requested.isEmpty()) {
                // Certificate facts and submission claims are rendered by server code, never model prose.
                if (context.certificates().used()) return new AgentChatResponse(context.certificates().answer(),
                        context.certificates().responseStatus(),context.toolRounds(),context.trace());
                var nonAnalysis = nonAnalysisReply(assistant.path("content").textValue(), context.trace(), context.toolRounds());
                if (nonAnalysis != null) return nonAnalysis;
                if(!routeCorrectionUsed && !limitReached && context.trace().isEmpty() && (certificates!=null || policy!=null)) {
                    routeCorrectionUsed=true;
                    // Discard the ungrounded model text. Keep the same request, identity and tool budgets.
                    messages.addObject().put("role","system").put("content","本轮尚未执行业务工具，刚才的自然语言不能作为业务结果。请重新判断当前用户意图并调用对应的已注册工具。"+
                            (certificates!=null?"请假、在校证明或用章即使缺少事由/日期，也应调用 prepare_certificate_application，只填已知字段，由业务工具追问。":"")+
                            "无法确定意图或确属不支持/权限拒绝时，按现有 NON_ANALYSIS 控制 JSON 返回；不要补造业务状态或成绩。");
                    continue;
                }
                if (!context.business().evidenceAvailable()) return noEvidence(context.trace(), context.business().nextActions(), context.toolRounds(), limitReached);
                return new AgentChatResponse(context.business().analysisAvailable()
                                ? AcademicAnswerGrounding.ground(assistant.path("content").asText(), context.business())
                                : assistant.path("content").asText(),
                        limitReached ? "TOOL_LIMIT" : "COMPLETED", context.toolRounds(), context.trace());
            }
            if (limitReached) return noEvidence(context.trace(), context.business().nextActions(), context.toolRounds(), true);
            // Validate IDs for the entire batch before executing anything.
            for (JsonNode call : requested) {
                context.registerCallId(call.path("id").asText());
            }
            messages.add(assistant);
            for (JsonNode call : requested) {
                context.checkDeadline();
                String name = call.path("function").path("name").asText();
                String eventId = "tool-" + (context.trace().size() + 1);
                String eventLabel = toolLabel(name);
                AcademicToolResult<?> result;
                if (!context.tryStartToolCall()) {
                    result = new AcademicToolResult<>(name, "TOOL_LIMIT", "本请求工具执行次数已达上限", null);
                } else {
                    boolean policyCall = PolicySkill.TOOL.equals(name) && policy != null;
                    boolean certificateCall = certificates!=null && certificates.handles(name);
                    String selected=certificateCall?"certificate":policyCall?"policy":"academic";
                    String label=certificateCall?"学生事务办理":policyCall?"政策问答":"学业分析";
                    events.accept(AgentExecutionEvent.progress("skill-"+selected,label,"done","已选择对应服务"));
                    events.accept(AgentExecutionEvent.progress(eventId,eventLabel,"running",certificateCall?"正在准备或查询申请":policyCall?"正在检索政策原文":"正在查询学业数据"));
                    String arguments = call.path("function").path("arguments").asText();
                    result = certificateCall?certificates.execute(name,arguments,context):policyCall?policy.execute(arguments,context.identity())
                            :tools.execute(name,arguments,context.business().analysis());
                }
                context.checkDeadline();
                String dataStatus = result.data() == null ? null : mapper.valueToTree(result.data()).path("status").textValue();
                context.addTrace(new AgentChatResponse.ToolTrace(result.tool(), result.status(), dataStatus));
                boolean complete = "OK".equals(result.status()) && !"MISSING_DATA".equals(dataStatus)
                        && !"INSUFFICIENT_DATA".equals(dataStatus) && !"EMPTY".equals(dataStatus);
                events.accept(AgentExecutionEvent.progress(eventId, eventLabel, complete ? "done" : "warning",
                        complete ? "查询完成" : toolStatus(result.status(), dataStatus)));
                if ("OK".equals(result.status())) emitEvidence(result.data(), events);
                // A real business permission denial stops this request, including the remaining batch.
                if ("ACCESS_DENIED".equals(result.status())) {context.certificates().clear();return refused(context.trace(),context.toolRounds()+1);}
                context.business().record(result);
                messages.addObject().put("role", "tool").put("tool_call_id", call.path("id").asText())
                        .put("content", resultJson(result));
            }
            context.finishToolRound();
            if (context.limitReached()) {
                messages.addObject().put("role", "system")
                        .put("content", "本请求工具执行已达上限。只基于当前工具结果总结，明确说明未完成的部分，不再请求工具。");
            }
        }
    }

    private String toolLabel(String name) {
        return switch (name) {
            case "prepare_certificate_application", "prepare_enrollment_certificate" -> "准备申请草稿";
            case "list_my_certificate_applications" -> "查询本人申请";
            case "get_my_certificate_application" -> "查询申请审核进度";
            case "search_policy_documents" -> "检索政策与来源";
            case "get_academic_context" -> "读取学业资料与培养方案";
            case "get_academic_assessment" -> "读取成绩单并分析学业情况";
            case "get_recent_course_performance" -> "分析近期课程表现";
            case "get_academic_trend" -> "查询成绩趋势";
            default -> "检查查询能力";
        };
    }

    private String toolStatus(String status, String dataStatus) {
        if ("ACCESS_DENIED".equals(status)) return "当前请求无权读取";
        if ("SERVICE_UNAVAILABLE".equals(status)) return "查询服务暂不可用";
        if ("EMPTY".equals(dataStatus)) return "未找到相关政策";
        if ("MISSING_DATA".equals(status) || "MISSING_DATA".equals(dataStatus)) return "资料尚未齐全";
        if ("INSUFFICIENT_DATA".equals(dataStatus)) return "取得部分数据，覆盖不足";
        if ("TOOL_LIMIT".equals(status)) return "已达到本轮查询上限";
        return "本次查询未完成";
    }

    /** UI projections use computed Tool DTO values, not numbers extracted from model prose. */
    private void emitEvidence(Object data, Consumer<AgentExecutionEvent> events) {
        if (data instanceof PolicySkill.Output policyData && !policyData.passages().isEmpty()) {
            events.accept(new AgentExecutionEvent("evidence", Map.of("kind", "policy", "sources",
                    policyData.passages().stream().map(p -> Map.of("title", p.title(), "pageRange", p.pageRange())).distinct().toList())));
        } else if (data instanceof AcademicToolDtos.AssessmentOutput assessment) {
            var metrics = List.of(metric("官方 GPA", assessment.officialGpaAvailable() ? assessment.officialGpa() : null),
                    metric("已获学分", assessment.totalEarnedCredits()), metric("待核实事项", assessment.issueCourseCount()),
                    metric("预警等级", assessment.warningLevel()));
            events.accept(new AgentExecutionEvent("evidence", Map.of("kind", "overview", "metrics", metrics)));
        } else if (data instanceof AcademicToolDtos.TrendOutput trend) {
            events.accept(new AgentExecutionEvent("evidence", Map.of("kind", "trend", "semesters", trend.semesters().stream().map(semester -> {
                Map<String,Object> row = new LinkedHashMap<>();
                row.put("semester", semester.semester()); row.put("weightedGpa", semester.weightedGpa());
                row.put("gpaCourseCount", semester.gpaCourseCount()); row.put("averageNumericScore", semester.averageNumericScore());
                return row;
            }).toList())));
        } else if (data instanceof AcademicToolDtos.RecentOutput recent) {
            events.accept(new AgentExecutionEvent("evidence", Map.of("kind", "recent", "semester", recent.semester() == null ? "" : recent.semester(),
                    "courses", recent.focusCourses().stream().map(course -> {
                        Map<String,Object> row = new LinkedHashMap<>(); row.put("name", course.name());
                        row.put("score", course.score()); row.put("reason", course.reason()); return row;
                    }).toList())));
        }
    }

    private Map<String,Object> metric(String label, Object value) {
        Map<String,Object> item = new LinkedHashMap<>(); item.put("label", label); item.put("value", value); return item;
    }

    /** Model identifies intent only. Allowed non-analysis replies are fixed server text, never model claims. */
    private AgentChatResponse nonAnalysisReply(String content, List<AgentChatResponse.ToolTrace> trace, int rounds) {
        if (content == null || content.length() > 512 || !content.stripLeading().startsWith("{")) return null;
        try {
            JsonNode decision = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content);
            if (!decision.isObject() || decision.size() != 2
                    || !"NON_ANALYSIS".equals(decision.path("responseType").textValue())
                    || !decision.path("reason").isTextual()) return null;
            return switch (decision.path("reason").textValue()) {
                case "OTHER_STUDENT" -> refused(trace, rounds);
                case "UNSUPPORTED_CAPABILITY" -> new AgentChatResponse(
                        certificates==null?"证明办理请使用服务大厅的电子证明功能。":"目前可办理在校证明、请假条和用章申请；其他事项请使用服务大厅。",
                        "OUT_OF_SCOPE", rounds, trace);
                case "NEEDS_CLARIFICATION" -> new AgentChatResponse(
                        certificates==null?"你想了解课程成绩、学业情况，还是校园政策？":"你想查询学业、政策，还是办理学生事务？",
                        "NEEDS_CLARIFICATION", rounds, trace);
                default -> null;
            };
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private AgentChatResponse refused(List<AgentChatResponse.ToolTrace> trace, int rounds) {
        return new AgentChatResponse(
                certificates==null?"不能查看其他同学的成绩，只能查询你自己的学业信息。":"只能查询和办理你本人的事项。",
                "REFUSED", rounds, trace);
    }

    private String resultJson(AcademicToolResult<?> result) {
        try { return mapper.writeValueAsString(result); }
        catch (JsonProcessingException e) { throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "学业工具结果无法编码"); }
    }

    private AgentChatResponse noEvidence(List<AgentChatResponse.ToolTrace> trace, List<String> nextActions, int rounds, boolean limit) {
        String answer;
        if (trace.stream().anyMatch(item -> PolicySkill.TOOL.equals(item.tool()))) {
            boolean failed = trace.stream().anyMatch(item -> PolicySkill.TOOL.equals(item.tool()) && "SERVICE_UNAVAILABLE".equals(item.status()));
            boolean empty = trace.stream().anyMatch(item -> PolicySkill.TOOL.equals(item.tool()) && "EMPTY".equals(item.dataStatus()));
            boolean clarify = trace.stream().anyMatch(item -> PolicySkill.TOOL.equals(item.tool()) && "NEEDS_CLARIFICATION".equals(item.dataStatus()));
            String message = clarify ? "请说明你是本科生还是研究生。" : failed ? "政策检索暂不可用，请稍后重试。" : empty ? "知识库中暂未找到相关政策。" : "本次未完成政策查询，请重试。";
            return new AgentChatResponse(message, limit ? "TOOL_LIMIT" : "DATA_UNAVAILABLE", rounds, trace);
        }
        if (!nextActions.isEmpty()) answer = "请先：" + String.join("；", nextActions) + "。";
        else if (trace.stream().anyMatch(item -> "SERVICE_UNAVAILABLE".equals(item.status())))
            answer = "学业分析暂不可用，请稍后重试。";
        else if (trace.stream().anyMatch(item -> "MISSING_DATA".equals(item.status())))
            answer = "缺少学业资料，请检查成绩单和匹配的培养方案。";
        else answer = trace.isEmpty() && (certificates!=null || policy!=null)?"暂未完成本次办理或查询，请重试。":"暂未取得分析结果，请说明想了解的学业问题后重试。";
        return new AgentChatResponse(answer, limit ? "TOOL_LIMIT" : "DATA_UNAVAILABLE", rounds, trace);
    }

}
