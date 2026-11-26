-- Independent per-conversation historical reference. Raw messages and last message IDs are unchanged.
USE student_platform;
SET NAMES utf8mb4;
CREATE TABLE IF NOT EXISTS agent_conversation_summary (
    conversation_id BIGINT PRIMARY KEY,
    summary TEXT NOT NULL,
    covered_message_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_agent_summary_conversation FOREIGN KEY (conversation_id) REFERENCES agent_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
