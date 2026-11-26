package com.college.student_service_platform.agent.certificate;

import com.college.student_service_platform.dto.AgentCertificateDtos.*;
import java.util.*;

/** Transient intentions only. No database draft or official application exists until commit/confirmation. */
public final class CertificateRequestState {
    private final Map<String, Proposal> proposals = new LinkedHashMap<>();
    private final Map<String, Ref> refs = new LinkedHashMap<>();
    private Output latest;
    public Proposal proposal() { return proposals.values().stream().reduce((a,b)->b).orElse(null); }
    public Proposal proposal(String type) { return proposals.values().stream().filter(p->p.certificateType().equals(type)).reduce((a,b)->b).orElse(null); }
    public List<Proposal> proposals() {return List.copyOf(proposals.values());}
    public void propose(Proposal value) { proposals.put(value.id(),value); }
    public void clear() { proposals.clear(); refs.clear(); latest=null; }
    public void reference(Ref ref) { refs.put(ref.kind()+":"+ref.id(), ref); }
    public List<Ref> references() { return List.copyOf(refs.values()); }
    public void record(Output value) { latest = value; }
    public boolean used() { return latest != null; }
    public String answer() { return proposals.size()>1 && "READY_FOR_CONFIRMATION".equals(latest.status()) ? "已准备"+proposals.size()+"份申请草稿，请分别核对并确认。" : latest.message(); }
    public String responseStatus() { return switch (latest.status()) {case "NEEDS_INPUT" -> "NEEDS_CLARIFICATION";case "UNAVAILABLE","MISSING_DATA" -> "DATA_UNAVAILABLE";default -> "COMPLETED";}; }
}
