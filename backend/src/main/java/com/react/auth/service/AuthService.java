package com.react.auth.service;

import com.react.auth.dto.LoginRequest;
import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SignupRequest;
import com.react.auth.dto.SignupResponse;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthService {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AccountEmailService accountEmail;

    @Transactional
    public SignupResponse signup(SignupRequest request) {
        User user = registerWithMailboxProof(request);
        return new SignupResponse(user.getId(), user.getEmail(), user.getName(),
                user.getCreatedAt().atZone(SEOUL).toOffsetDateTime());
    }

    User registerWithMailboxProof(SignupRequest request) {
        String email = normalizeEmail(request.email());

        // BCrypt 입력 길이 검사
        if (request.password()
                .getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        checkAvailable(email);
        accountEmail.consumeSignupProof(email, request.verificationToken());
        var user = new User(email, passwordEncoder.encode(request.password()), request.name().strip());
        return save(user, request.termsVersion(), request.privacyVersion());
    }

    User registerWithProviderContact(SocialProviderClient.Profile profile, String name,
                                     String termsVersion, String privacyVersion) {
        if (profile.email().isEmpty()) throw new BusinessException(ErrorCode.INVALID_EMAIL_VERIFICATION);
        checkAvailable(profile.email());
        var user = new User(profile.email(), passwordEncoder.encode(UUID.randomUUID().toString()), name.strip());
        user.requireEmailPasswordSetup();
        return save(user, termsVersion, privacyVersion);
    }

    private void checkAvailable(String email) {
        if (userRepository.existsByEmail(email)) {
            throw new BusinessException(ErrorCode.EMAIL_ALREADY_EXISTS);
        }
    }

    private User save(User user, String termsVersion, String privacyVersion) {
        user.acceptTerms(termsVersion, privacyVersion);
        // DB UNIQUE 제약으로 동시 가입 요청 보호
        try {
            return userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {

            if (isEmailDuplicate(e)) {
                throw new BusinessException(
                        ErrorCode.EMAIL_ALREADY_EXISTS
                );
            }

            throw e;
        }
    }

    @Transactional
    public LoginResponse login(LoginRequest request) {

        String email = normalizeEmail(request.email());

        User user = userRepository.findForEmailAuthentication(email)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INVALID_CREDENTIALS
                ));

        // DB Collation과 Redis 이메일 식별 기준의 불일치 방지
        if (!normalizeEmail(user.getEmail()).equals(email)
                || user.isEmailPasswordSetupRequired()
                || !passwordEncoder.matches(
                request.password(),
                user.getPasswordHash()
        )) {

            throw new BusinessException(
                    ErrorCode.INVALID_CREDENTIALS
            );
        }

        return new LoginResponse(
                user.getId(),
                user.getEmail(),
                user.getName(),
                true
        );
    }

    static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private boolean isEmailDuplicate(
            DataIntegrityViolationException exception
    ) {
        Throwable cause = exception;

        while (cause != null) {

            if (cause instanceof SQLException sqlException
                    && sqlException.getErrorCode() == 1062
                    && sqlException.getMessage() != null
                    && sqlException.getMessage()
                    .contains("uk_users_email")) {

                return true;
            }

            cause = cause.getCause();
        }

        return false;
    }
}
