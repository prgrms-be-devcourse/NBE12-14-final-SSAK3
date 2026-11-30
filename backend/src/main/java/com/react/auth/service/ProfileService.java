package com.react.auth.service;

import com.react.auth.dto.MeResponse;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProfileService {
    private final JdbcClient jdbc;

    @Transactional(readOnly = true)
    public MeResponse me(long userId) {
        return jdbc.sql("""
                SELECT u.id, u.email, u.name, p.user_id IS NOT NULL AS has_avatar
                FROM users u LEFT JOIN host_profile_photos p ON p.user_id = u.id
                WHERE u.id = ?
                """).param(userId).query((row, index) -> new MeResponse(row.getLong("id"),
                row.getString("email"), row.getString("name"), row.getBoolean("has_avatar")))
                .optional().orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
    }

    @Transactional
    public MeResponse rename(long userId, String name) {
        jdbc.sql("UPDATE users SET name = ? WHERE id = ?").params(name.strip(), userId).update();
        return me(userId);
    }

    @Transactional(readOnly = true)
    public byte[] avatar(long userId) {
        return jdbc.sql("SELECT thumbnail FROM host_profile_photos WHERE user_id = ?")
                .param(userId).query((row, index) -> row.getBytes(1)).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    @Transactional
    public void replaceAvatar(long userId, byte[] thumbnail) {
        // Serialize photo replacement with deletion of the parent account.
        jdbc.sql("SELECT id FROM users WHERE id = ? FOR UPDATE").param(userId).query(Long.class)
                .optional().orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
        jdbc.sql("""
                INSERT INTO host_profile_photos (user_id, thumbnail) VALUES (?, ?) AS incoming
                ON DUPLICATE KEY UPDATE thumbnail = incoming.thumbnail
                """).params(userId, thumbnail).update();
    }

    @Transactional
    public void removeAvatar(long userId) {
        jdbc.sql("DELETE FROM host_profile_photos WHERE user_id = ?").param(userId).update();
    }
}
