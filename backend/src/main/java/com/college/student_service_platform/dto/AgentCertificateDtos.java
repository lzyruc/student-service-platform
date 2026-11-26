package com.college.student_service_platform.dto;

import java.time.LocalDateTime;
import java.util.List;

public final class AgentCertificateDtos {
    private AgentCertificateDtos() { }
    public record Content(String certificateType, String purpose, String startAt, String endAt) { }
    public record Proposal(String id, Integer expectedVersion, String purpose, Profile profile,
                           String certificateType, String startAt, String endAt) {
        public Proposal(String id,Integer expectedVersion,String purpose,Profile profile) {this(id,expectedVersion,purpose,profile,"在校证明","","");}
    }
    public record Ref(String kind, String id, Integer version) { }
    /** UI business values. These are only returned after the exchange has committed. */
    public record Card(String kind, String draftId, Integer version, Long applicationId,
                       String certificateType, String purpose, String status, String studentName,
                       String studentNo, String major, String grade, boolean canConfirm,
                       boolean fileAvailable, String downloadPath, String opinion, LocalDateTime expiresAt, String startAt, String endAt) { }
    public record MessageCards(long messageId, List<Card> cards) { }
    /** Model sees business status and opaque resource references, not student profile or file paths. */
    public record Summary(String kind, String id, Integer version, String purpose, String status, boolean fileAvailable, String certificateType, String startAt, String endAt) { }
    public record Output(String status, String message, List<Summary> items) { }
    public record Profile(String studentName, String studentNo, String major, String grade) { }
}
