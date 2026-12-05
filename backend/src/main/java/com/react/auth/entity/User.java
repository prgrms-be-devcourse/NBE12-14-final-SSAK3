package com.react.auth.entity;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneId;

@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User {

    public static final String TERMS_VERSION = "2026-12-02";
    public static final String PRIVACY_VERSION = "2026-12-02";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 255)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(name = "email_password_setup_required", nullable = false)
    private boolean emailPasswordSetupRequired;

    @Column(name = "warmup_account", nullable = false)
    private boolean warmupAccount;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "terms_version", length = 16)
    private String termsVersion;

    @Column(name = "privacy_version", length = 16)
    private String privacyVersion;

    @Column(name = "terms_accepted_at")
    private LocalDateTime termsAcceptedAt;

    public void acceptTerms(String termsVersion, String privacyVersion) {
        if (!TERMS_VERSION.equals(termsVersion) || !PRIVACY_VERSION.equals(privacyVersion)) {
            throw new BusinessException(ErrorCode.TERMS_VERSION_CHANGED);
        }
        this.termsVersion = termsVersion;
        this.privacyVersion = privacyVersion;
        this.termsAcceptedAt = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
    }

    public void changePasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
        this.emailPasswordSetupRequired = false;
    }

    public void requireEmailPasswordSetup() {
        this.emailPasswordSetupRequired = true;
    }

    public User(String email, String passwordHash, String name) {
        this.email = email;
        this.passwordHash = passwordHash;
        this.name = name;
        this.createdAt = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
    }

    public static User createWarmupAccount(String email, String passwordHash) {
        User user = new User(email, passwordHash, "WARMUP");
        user.warmupAccount = true;
        return user;
    }
}