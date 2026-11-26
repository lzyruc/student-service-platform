-- Additive migration. No existing application or approval records are changed.
USE student_platform;
SET NAMES utf8mb4;
CREATE TABLE IF NOT EXISTS agent_certificate_draft (
    id VARCHAR(36) PRIMARY KEY,
    student_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    purpose VARCHAR(200) NOT NULL,
    profile_json VARCHAR(1000) NOT NULL,
    content_version INT NOT NULL,
    draft_status VARCHAR(20) NOT NULL,
    application_id BIGINT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_certificate_draft_conversation FOREIGN KEY (conversation_id) REFERENCES agent_conversation(id) ON DELETE CASCADE,
    CONSTRAINT ck_certificate_draft_state CHECK (draft_status IN ('READY','SUBMITTED')),
    INDEX idx_certificate_draft_owner (student_id, conversation_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_certificate_card (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    student_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL,
    card_kind VARCHAR(20) NOT NULL,
    resource_id VARCHAR(36) NOT NULL,
    content_version INT NULL,
    CONSTRAINT fk_certificate_card_conversation FOREIGN KEY (conversation_id) REFERENCES agent_conversation(id) ON DELETE CASCADE,
    CONSTRAINT fk_certificate_card_message FOREIGN KEY (message_id) REFERENCES agent_conversation_message(id) ON DELETE CASCADE,
    CONSTRAINT ck_certificate_card_kind CHECK (card_kind IN ('DRAFT','APPLICATION')),
    INDEX idx_certificate_card_message (conversation_id, message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
