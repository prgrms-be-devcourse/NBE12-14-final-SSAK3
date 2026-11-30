-- 탈퇴한 강연의 원문이나 계정 정보 없이 외부 응답 삭제만 재개한다.
-- 아직 응답 ID가 없는 전송은 서명된 웹훅의 report_attempt로 식별한다.
CREATE TABLE withdrawn_report_attempts (
    attempt_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    response_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NULL,
    next_action_at DATETIME(6) NOT NULL,
    PRIMARY KEY (attempt_key),
    UNIQUE KEY uk_withdrawn_response (response_id),
    KEY idx_withdrawn_response_due (next_action_at, response_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
