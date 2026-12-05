package com.react.auth.service;

import com.react.auth.dto.WithdrawalRequest;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.auth.repository.WithdrawalRepository;
import com.react.auth.security.HostPrincipal;
import com.react.room.entity.LectureRoomStatus;
import com.react.room.service.LectureRoomService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
@RequiredArgsConstructor
public class WarmupAccountService {

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final WithdrawalRepository withdrawalRepository;
    private final WithdrawalService withdrawalService;
    private final LectureRoomService lectureRoomService;
    private final PlatformTransactionManager transactionManager;

    @Transactional
    public long create(String email, String password) {
        validateCredentials(email, password);

        var existing = users.findByEmail(email);

        // 계정 생성 응답이 유실되어도 같은 계정을 재사용한다.
        if (existing.isPresent()) {
            User user = existing.get();
            validateAccount(user, email, password);
            return user.getId();
        }

        User user = User.createWarmupAccount(
                email,
                passwords.encode(password)
        );

        return users.saveAndFlush(user).getId();
    }

    public int cleanup(String email, String password) {
        validateCredentials(email, password);

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );

        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        // 강연방 종료와 회원 탈퇴는 별도의 트랜잭션에서 처리한다.
        // 종료된 강연방 엔티티가 회원 탈퇴 시 영속성 컨텍스트에 남지 않도록 한다.
        Long userId = transaction.execute(
                status -> endLiveRooms(email, password)
        );

        if (userId == null) {
            return 0;
        }

        // 강연방 종료가 커밋된 뒤 새로운 트랜잭션에서 회원을 탈퇴시킨다.
        Integer reportCount = transaction.execute(
                status -> withdrawAccount(userId, email, password)
        );

        if (reportCount == null) {
            throw new IllegalStateException("예열 계정 정리 결과가 존재하지 않습니다.");
        }

        return reportCount;
    }

    private Long endLiveRooms(String email, String password) {
        var existing = users.findByEmail(email);

        // 정상 탈퇴했거나 계정 생성에 실패한 경우에도 안전하게 종료한다.
        if (existing.isEmpty()) {
            return null;
        }

        User user = users.findForUpdate(existing.get().getId())
                .orElse(null);

        if (user == null) {
            return null;
        }

        validateAccount(user, email, password);

        var rooms = withdrawalRepository.ownedRooms(user.getId(), true);

        var preview = withdrawalService.preview(user.getId(), null);

        if (preview.socialProvider() != null) {
            throw new IllegalStateException("소셜 계정은 예열 정리 대상이 아닙니다.");
        }

        validateRooms(rooms);

        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                new HostPrincipal(user.getId(), user.getEmail()),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_HOST"))
        );

        // 강연방 생성 응답 유실 또는 강제 종료로 LIVE 방이 남아 있어도 종료한다.
        for (var room : rooms) {
            if (room.status() == LectureRoomStatus.LIVE) {
                lectureRoomService.end(room.id(), authentication);
            }
        }

        return user.getId();
    }

    private int withdrawAccount(
            long userId,
            String email,
            String password
    ) {
        User user = users.findForUpdate(userId)
                .orElse(null);

        // 이미 정리된 경우에는 중복 삭제하지 않는다.
        if (user == null) {
            return 0;
        }

        // 새로운 트랜잭션에서도 계정과 삭제 범위를 다시 검증한다.
        validateAccount(user, email, password);

        var rooms = withdrawalRepository.ownedRooms(userId, true);

        validateRooms(rooms);

        var preview = withdrawalService.preview(userId, null);

        if (preview.socialProvider() != null) {
            throw new IllegalStateException("소셜 계정은 예열 정리 대상이 아닙니다.");
        }

        if (preview.liveCount() > 0) {
            throw new IllegalStateException("종료되지 않은 예열 강연방이 존재합니다.");
        }

        int reportCount = preview.reportCount();

        // 보고서가 잘못 생성된 경우에도 정리를 먼저 수행한다.
        withdrawalService.withdraw(
                userId,
                new WithdrawalRequest(
                        password,
                        preview.confirmationToken()
                ),
                null
        );

        return reportCount;
    }

    private void validateRooms(
            List<WithdrawalRepository.OwnedRoom> rooms
    ) {
        // 예열 전용 계정이라도 정리할 강연방의 범위를 확인한다.
        for (var room : rooms) {
            if (!room.title().startsWith("WARMUP-")) {
                throw new IllegalStateException("예열 강연방이 아닌 데이터가 존재합니다.");
            }
        }
    }

    private void validateCredentials(String email, String password) {
        if (email == null
                || !email.matches("warmup-[a-f0-9]{24}@example\\.test")
                || password == null
                || !password.matches("[a-f0-9]{48}")) {
            throw new IllegalArgumentException("예열 계정 형식이 올바르지 않습니다.");
        }
    }

    private void validateAccount(User user, String email, String password) {
        if (!user.isWarmupAccount()
                || !user.getEmail().equals(email)
                || !passwords.matches(password, user.getPasswordHash())) {
            throw new IllegalStateException("예열 계정 검증에 실패했습니다.");
        }
    }
}
