-- Apply once after 2026-11-26-agent-certificates.sql. Existing drafts remain enrollment certificates.
USE student_platform;
SET NAMES utf8mb4;
ALTER TABLE agent_certificate_draft ADD COLUMN certificate_type VARCHAR(100) NOT NULL DEFAULT '在校证明';
ALTER TABLE agent_certificate_draft ADD COLUMN start_at DATE NULL;
ALTER TABLE agent_certificate_draft ADD COLUMN end_at DATE NULL;
