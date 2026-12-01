package com.react.auth.service;

import com.react.auth.entity.User;
import com.react.auth.event.PasswordChanged;
import com.react.auth.repository.MailChallengeRepository;
import com.react.auth.repository.UserRepository;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

@Service
@Transactional
public class AccountEmailService {
    private final MailChallengeRepository challenges;
    private final UserRepository users;
    private final AccountMailer mail;
    private final PasswordEncoder passwords;
    private final ApplicationEventPublisher events;
    private final String publicUrl;
    private final SecureRandom random = new SecureRandom();

    public AccountEmailService(MailChallengeRepository challenges, UserRepository users, AccountMailer mail,
                               PasswordEncoder passwords, ApplicationEventPublisher events,
                               @Value("${app.auth.public-url:}") String publicUrl) {
        this.challenges = challenges;
        this.users = users;
        this.mail = mail;
        this.passwords = passwords;
        this.events = events;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
    }

    public void sendCode(String address) {
        String email = AuthService.normalizeEmail(address);
        mail.requireConfigured();
        if (users.existsByEmail(email)) throw new BusinessException(ErrorCode.EMAIL_ALREADY_EXISTS);
        String key = reserve("signup", email);
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        challenges.storeCode(key, passwords.encode(code));
        mail.send(email, "회원가입 이메일 인증", "인증번호는 " + code + "입니다. 10분 이내에 회원가입 화면에 입력해 주세요.");
    }

    // 틀린 코드의 시도 횟수도 다음 요청에 반영되어야 한다.
    @Transactional(noRollbackFor = BusinessException.class)
    public String verifyCode(String address, String code) {
        String key = digest("signup/" + AuthService.normalizeEmail(address));
        var state = challenges.lockCode(key).orElseThrow(() -> new BusinessException(ErrorCode.INVALID_EMAIL_VERIFICATION));
        if (state.attempts() >= 5) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        if (!passwords.matches(code, state.codeHash())) {
            challenges.countAttempt(key);
            throw new BusinessException(ErrorCode.INVALID_EMAIL_VERIFICATION);
        }
        String proof = token();
        challenges.storeProof(key, digest(proof));
        return proof;
    }

    public void consumeSignupProof(String normalizedEmail, String proof) {
        if (proof == null || !challenges.consumeProof(digest("signup/" + normalizedEmail), digest(proof))) {
            throw new BusinessException(ErrorCode.INVALID_EMAIL_VERIFICATION);
        }
    }

    public void findAccount(String address) {
        String email = AuthService.normalizeEmail(address);
        mail.requireConfigured();
        reserve("find", email);
        String body = exactAccount(users.findByEmail(email), email)
                .filter(user -> !user.isEmailPasswordSetupRequired())
                .map(user -> "강연자 로그인에 사용하는 이메일은 " + user.getEmail() + "입니다.").orElse(null);
        mail.sendRecoveryAfterCommit(email, "가입 이메일 안내", body);
    }

    public void requestReset(String address, Long signedInUserId) {
        String email = AuthService.normalizeEmail(address);
        mail.requireConfigured();
        if (publicUrl.isBlank()) throw new BusinessException(ErrorCode.MAIL_UNAVAILABLE);
        // 탈퇴·재설정과 같은 순서로 계정을 먼저 잠그고 해당 계정에 속한 토큰을 변경한다.
        Optional<User> account = exactAccount(users.findForEmailAuthentication(email), email);
        Optional<User> recipient = account.filter(user -> maySetPassword(user, signedInUserId));
        String purpose = "reset";
        if (account.filter(User::isEmailPasswordSetupRequired).isPresent()) {
            // 다른 브라우저의 복구 요청은 소유자의 첫 설정 링크와 재발송 대기에 영향을 주지 않는다.
            purpose = recipient.isPresent() ? "password-setup" : "password-setup-unavailable";
        }
        String key = reserve(purpose, email);
        String body = recipient.map(user -> {
            String secret = token();
            challenges.storeReset(key, digest(secret), user.getId());
            String instruction = user.isEmailPasswordSetupRequired()
                    ? "이 소셜 계정으로 로그인한 브라우저에서 아래 링크를 열고 15분 이내에 첫 비밀번호를 설정해 주세요."
                    : "아래 링크에서 15분 이내에 새 비밀번호를 설정해 주세요.";
            return instruction + "\n"
                    + publicUrl + "/reset-password#token=" + secret + "\n직접 요청하지 않았다면 이 메일을 무시해 주세요.";
        }).orElse(null);
        mail.sendRecoveryAfterCommit(email, "비밀번호 재설정", body);
    }

    public void resetPassword(String secret, String password, Long signedInUserId) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw new BusinessException(ErrorCode.INVALID_INPUT);
        String tokenHash = digest(secret);
        long userId = challenges.resetUser(tokenHash).orElseThrow(AccountEmailService::invalidReset);
        User user = users.findForUpdate(userId).orElseThrow(AccountEmailService::invalidReset);
        if (!maySetPassword(user, signedInUserId) || !challenges.consumeReset(tokenHash, userId)) throw invalidReset();
        user.changePasswordHash(passwords.encode(password));
        events.publishEvent(new PasswordChanged(userId));
    }

    private static boolean maySetPassword(User user, Long signedInUserId) {
        return !user.isEmailPasswordSetupRequired() || user.getId().equals(signedInUserId);
    }

    private Optional<User> exactAccount(Optional<User> candidate, String email) {
        // DB의 악센트 무시 비교가 다른 메일함에 대한 복구 권한을 주지 않도록 한다.
        return candidate.filter(user -> AuthService.normalizeEmail(user.getEmail()).equals(email));
    }

    private String reserve(String purpose, String email) {
        String key = digest(purpose + "/" + email);
        if (!challenges.reserve(key)) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        return key;
    }

    private String token() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static BusinessException invalidReset() {
        return new BusinessException(ErrorCode.INVALID_RESET_TOKEN);
    }
}
