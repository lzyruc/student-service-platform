package com.college.student_service_platform.agent.certificate;

import com.college.student_service_platform.agent.*;
import com.college.student_service_platform.agent.academic.*;
import com.college.student_service_platform.common.ApiException;
import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import com.college.student_service_platform.service.AgentCertificateService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class CertificateSkill {
    public static final String PREPARE="prepare_certificate_application", LEGACY_PREPARE="prepare_enrollment_certificate", LIST="list_my_certificate_applications", DETAIL="get_my_certificate_application";
    private static final Set<String> TYPES=Set.of("在校证明","请假条","用章申请");
    private final AgentCertificateService service;
    private final ObjectMapper mapper;
    private final String instructions;
    public CertificateSkill(AgentCertificateService service,ObjectMapper mapper) {
        this.service=service;this.mapper=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        instructions=AcademicSkill.loadPrompt("", "", "/agent/skills/certificate.md", "# Student Application Skill");
    }
    public String instructions() {return instructions+"\n当前北京时间日期："+java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))+"。相对日期按此日期理解；未给出的结束日期、时间跨度和事由应追问。";}
    public boolean handles(String name) {return Set.of(PREPARE,LEGACY_PREPARE,LIST,DETAIL).contains(name);}
    public List<AcademicToolDefinition> definitions() {
        var prepare=mapper.createObjectNode().put("type","object").put("additionalProperties",false);
        var props=prepare.putObject("properties");
        props.putObject("certificateType").put("type","string").putArray("enum").add("在校证明").add("请假条").add("用章申请");
        props.putObject("purpose").put("type","string").put("maxLength",200).put("description","用户明确给出的用途或事由；缺少时不填，后端将追问");
        for(String key:List.of("startAt","endAt"))props.putObject(key).put("type","string").put("pattern","[0-9]{4}-[0-9]{2}-[0-9]{2}").put("description","YYYY-MM-DD；请假需起止日期，不明确时不填以追问。修改时不填则保留已有日期");
        props.putObject("draftId").put("type","string").put("description","仅修改工具已返回的当前会话草稿时填写");
        props.putObject("expectedVersion").put("type","integer").put("minimum",1);prepare.putArray("required").add("certificateType");
        var list=mapper.createObjectNode().put("type","object").put("additionalProperties",false);
        list.putObject("properties").putObject("certificateType").put("type","string").putArray("enum").add("在校证明").add("请假条").add("用章申请");
        var detail=mapper.createObjectNode().put("type","object").put("additionalProperties",false);
        detail.putObject("properties").putObject("applicationId").put("type","integer").put("minimum",1);detail.putArray("required").add("applicationId");
        return List.of(new AcademicToolDefinition(PREPARE,"准备或修改本人的在校证明、请假条、用章申请草稿；缺少事由或请假日期则追问。不会正式提交，必须用户点击确认。",prepare),
                new AcademicToolDefinition(LIST,"查询本人最近10份申请和当前会话草稿，可按类型筛选；不需要成绩单。",list),
                new AcademicToolDefinition(DETAIL,"查询本人三类申请的真实审核状态和文件可用性。",detail));
    }
    public AcademicToolResult<?> execute(String name,String arguments,AgentRequestContext context) {
        try {
            if(arguments==null || arguments.length()>16384)throw new IllegalArgumentException();
            JsonNode args=mapper.readTree(arguments);if(args==null || !args.isObject())throw new IllegalArgumentException();
            boolean preparing=PREPARE.equals(name)||LEGACY_PREPARE.equals(name);
            Set<String> allowed=preparing?Set.of("certificateType","purpose","startAt","endAt","draftId","expectedVersion"):LIST.equals(name)?Set.of("certificateType"):Set.of("applicationId");
            for(var it=args.fieldNames();it.hasNext();)if(!allowed.contains(it.next()))throw new IllegalArgumentException();
            for(String key:List.of("certificateType","purpose","startAt","endAt","draftId"))if(args.has(key)&&!args.path(key).isTextual())throw new IllegalArgumentException();
            String type=args.has("certificateType")?args.path("certificateType").asText():null;
            if(type!=null && !TYPES.contains(type))throw new IllegalArgumentException("不支持的申请类型");
            Output output;
            if(preparing) {
                if(type==null && LEGACY_PREPARE.equals(name))type="在校证明";
                if(args.has("purpose") && args.path("purpose").asText().length()>200)throw new IllegalArgumentException();
                boolean edit=args.has("draftId");
                if(edit!=args.has("expectedVersion") || edit && (!args.path("expectedVersion").isInt() || args.path("expectedVersion").asInt()<1))throw new IllegalArgumentException();
                output=service.prepare(context,type,text(args,"purpose"),text(args,"startAt"),text(args,"endAt"),edit?args.path("draftId").asText():null,edit?args.path("expectedVersion").asInt():null);
            } else if(LIST.equals(name))output=service.list(context,type);
            else {
                if(!args.path("applicationId").isIntegralNumber() || !args.path("applicationId").canConvertToLong() || args.path("applicationId").asLong()<=0)throw new IllegalArgumentException();
                output=service.detail(context,args.path("applicationId").asLong());
            }
            context.certificates().record(output);return new AcademicToolResult<>(name,"OK",null,output);
        } catch (java.io.IOException | IllegalArgumentException e) {
            return new AcademicToolResult<>(name,"INVALID_ARGUMENT","申请类型、事由或日期不合法，请使用有效的YYYY-MM-DD并核对日期顺序",null);
        } catch(ApiException e) {
            if(e.getStatus().value()==403 || e.getStatus().value()==404)return new AcademicToolResult<>(name,"ACCESS_DENIED","申请或草稿不存在或无权访问",null);
            context.certificates().record(new Output("UNAVAILABLE",e.getMessage(),List.of()));return new AcademicToolResult<>(name,"SERVICE_UNAVAILABLE",e.getMessage(),null);
        } catch(RuntimeException e) {
            context.certificates().record(new Output("UNAVAILABLE","办理服务暂不可用，请稍后重试。",List.of()));return new AcademicToolResult<>(name,"SERVICE_UNAVAILABLE","办理服务暂不可用",null);
        }
    }
    private String text(JsonNode args,String key) {return args.has(key)?args.path(key).asText():null;}
}