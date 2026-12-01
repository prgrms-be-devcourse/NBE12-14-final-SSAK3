ALTER TABLE users
    ADD COLUMN terms_version VARCHAR(16) NULL,
    ADD COLUMN privacy_version VARCHAR(16) NULL,
    ADD COLUMN terms_accepted_at DATETIME(6) NULL;

-- 기존 회원의 동의를 소급하여 기록하지 않는다. 만료된 메일 증명은 정리 대상이다.
CREATE TABLE auth_mail_challenges (
    subject_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NULL,
    code_hash VARCHAR(100) NULL,
    token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    attempts INT NOT NULL DEFAULT 0,
    resend_after DATETIME(6) NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (subject_key),
    UNIQUE KEY uk_auth_mail_token (token_hash),
    KEY idx_auth_mail_expires (expires_at),
    CONSTRAINT fk_auth_mail_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
