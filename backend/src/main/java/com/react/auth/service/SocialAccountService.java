package com.react.auth.service;

import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SignupRequest;
import com.react.auth.dto.SocialSignupRequest;
import com.react.auth.entity.SocialIdentity;
import com.react.auth.entity.User;
import com.react.auth.repository.SocialIdentityRepository;
import com.react.auth.repository.UserRepository;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SocialAccountService {
    private final SocialIdentityRepository identities;
    private final UserRepository users;
    private final AuthService auth;

    @Transactional(readOnly = true)
    public Optional<LoginResponse> find(SocialProviderClient.Profile profile) {
        return identities.findByProviderAndSubject(profile.provider().key(), profile.subject())
                .map(SocialIdentity::getUser)
                .map(user -> new LoginResponse(user.getId(), user.getEmail(), user.getName(), true));
    }

    @Transactional
    public LoginResponse register(SocialProviderClient.Profile profile, SocialSignupRequest request) {
        if (find(profile).isPresent()) throw new BusinessException(ErrorCode.SOCIAL_ALREADY_REGISTERED);
        // 같은 트랜잭션에서 이메일 증명 소비, 약관 동의 및 제공자별 식별자 등록을 완료한다.
        var signup = auth.signup(new SignupRequest(request.email(), UUID.randomUUID().toString(), request.name(),
                request.verificationToken(), request.termsVersion(), request.privacyVersion()));
        User user = users.getReferenceById(signup.userId());
        try {
            identities.saveAndFlush(new SocialIdentity(user, profile.provider().key(), profile.subject()));
        } catch (DataIntegrityViolationException conflict) {
            // 별도 세션에서 동일한 소셜 신원으로 가입한 경우 새 사용자와 증명 소비도 롤백한다.
            if (conflict.getMostSpecificCause() instanceof SQLException sql && sql.getErrorCode() == 1062) {
                throw new BusinessException(ErrorCode.SOCIAL_ALREADY_REGISTERED);
            }
            throw conflict;
        }
        return new LoginResponse(signup.userId(), signup.email(), signup.name(), true);
    }
}
