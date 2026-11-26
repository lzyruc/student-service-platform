package com.college.student_service_platform.agent.certificate;

import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import java.util.*;

/** Transient intentions only. No database draft or official application exists until commit/confirmation. */
public final class CertificateRequestState {
    private final Map<String, Proposal> proposals = new LinkedHashMap<>();
    private final Map<String, Ref> refs = new LinkedHashMap<>();
    private final Map<String, Ref> preparedRefs = new LinkedHashMap<>();
    private Output preparation;
    private Output latest;
    public Proposal proposal() { return proposals.values().stream().reduce((a,b)->b).orElse(null); }
    public Proposal proposal(String type) { return proposals.values().stream().filter(p->p.certificateType().equals(type)).reduce((a,b)->b).orElse(null); }
    public List<Proposal> proposals() {return List.copyOf(proposals.values());}
    public void propose(Proposal value) { proposals.put(value.id(),value); }
    public void clear() { proposals.clear(); refs.clear(); preparedRefs.clear(); latest=null; preparation=null; }
    public void reference(Ref ref) { refs.put(ref.kind()+":"+ref.id(), ref); }
    /** Lookup results remain available to the model; preparation replies show the active drafts only. */
    public void preparedReference(Ref ref) { preparedRefs.put(ref.kind()+":"+ref.id(),ref); }
    public boolean hasPreparation() { return preparation != null; }
    public List<Ref> references() { return List.copyOf((hasPreparation()?preparedRefs:refs).values()); }
    public void record(Output value) { latest = value; }
    public void recordPreparation(Output value) { preparation=value; latest=value; }
    private Output response() { return hasPreparation()?preparation:latest; }
    public boolean used() { return latest != null; }
    public String answer() { var output=response(); return preparedRefs.size()>1 && "READY_FOR_CONFIRMATION".equals(output.status()) ? "已准备"+preparedRefs.size()+"份申请草稿，请分别核对并确认。" : output.message(); }
    public String responseStatus() { return switch (response().status()) {case "NEEDS_INPUT" -> "NEEDS_CLARIFICATION";case "UNAVAILABLE","MISSING_DATA" -> "DATA_UNAVAILABLE";default -> "COMPLETED";}; }
}
