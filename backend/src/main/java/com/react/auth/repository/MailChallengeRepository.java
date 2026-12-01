package com.react.auth.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class MailChallengeRepository {
    private final JdbcClient jdbc;

    public record CodeState(String codeHash, int attempts) {}

    // 같은 주소와 용도의 동시 발급은 기본키에서 직렬화된다.
    public boolean reserve(String key) {
        jdbc.sql("""
                INSERT INTO auth_mail_challenges (subject_key, expires_at) VALUES (?, UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE subject_key = subject_key
                """).param(key).update();
        return jdbc.sql("""
                UPDATE auth_mail_challenges
                SET resend_after = UTC_TIMESTAMP(6) + INTERVAL 1 MINUTE,
                    expires_at = UTC_TIMESTAMP(6) + INTERVAL 10 MINUTE,
                    attempts = 0, code_hash = NULL, token_hash = NULL, user_id = NULL
                WHERE subject_key = ? AND (resend_after IS NULL OR resend_after <= UTC_TIMESTAMP(6))
                """).param(key).update() == 1;
    }

    public void storeCode(String key, String codeHash) {
        jdbc.sql("UPDATE auth_mail_challenges SET code_hash = ? WHERE subject_key = ?")
                .params(codeHash, key).update();
    }

    public Optional<CodeState> lockCode(String key) {
        return jdbc.sql("""
                SELECT code_hash, attempts FROM auth_mail_challenges
                WHERE subject_key = ? AND code_hash IS NOT NULL AND expires_at > UTC_TIMESTAMP(6)
                FOR UPDATE
                """).param(key).query((rs, row) -> new CodeState(rs.getString(1), rs.getInt(2))).optional();
    }

    public void countAttempt(String key) {
        jdbc.sql("UPDATE auth_mail_challenges SET attempts = attempts + 1 WHERE subject_key = ?")
                .param(key).update();
    }

    public void storeProof(String key, String tokenHash) {
        jdbc.sql("""
                UPDATE auth_mail_challenges
                SET code_hash = NULL, token_hash = ?, expires_at = UTC_TIMESTAMP(6) + INTERVAL 10 MINUTE
                WHERE subject_key = ?
                """).params(tokenHash, key).update();
    }

    public boolean consumeProof(String key, String tokenHash) {
        return jdbc.sql("""
                DELETE FROM auth_mail_challenges
                WHERE subject_key = ? AND token_hash = ? AND user_id IS NULL AND expires_at > UTC_TIMESTAMP(6)
                """).params(key, tokenHash).update() == 1;
    }

    public void storeReset(String key, String tokenHash, long userId) {
        jdbc.sql("""
                UPDATE auth_mail_challenges SET user_id = ?, token_hash = ?,
                    expires_at = UTC_TIMESTAMP(6) + INTERVAL 15 MINUTE WHERE subject_key = ?
                """).params(userId, tokenHash, key).update();
    }

    public Optional<Long> resetUser(String tokenHash) {
        return jdbc.sql("""
                SELECT user_id FROM auth_mail_challenges
                WHERE token_hash = ? AND user_id IS NOT NULL AND expires_at > UTC_TIMESTAMP(6)
                """).param(tokenHash).query(Long.class).optional();
    }

    public boolean consumeReset(String tokenHash, long userId) {
        return jdbc.sql("""
                DELETE FROM auth_mail_challenges
                WHERE token_hash = ? AND user_id = ? AND expires_at > UTC_TIMESTAMP(6)
                """).params(tokenHash, userId).update() == 1;
    }

    public void purgeExpired() {
        jdbc.sql("DELETE FROM auth_mail_challenges WHERE expires_at <= UTC_TIMESTAMP(6) LIMIT 10000").update();
    }
}
