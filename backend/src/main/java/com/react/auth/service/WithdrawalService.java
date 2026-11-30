package com.react.auth.service;

import com.react.auth.dto.WithdrawalPreview;
import com.react.auth.dto.WithdrawalRequest;
import com.react.auth.entity.User;
import com.react.auth.event.AccountWithdrawn;
import com.react.auth.repository.UserRepository;
import com.react.auth.repository.WithdrawalRepository;
import com.react.auth.repository.WithdrawalRepository.OwnedRoom;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.room.event.RoomDeletedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;

@Service
@RequiredArgsConstructor
public class WithdrawalService {
    private final UserRepository users;
    private final WithdrawalRepository withdrawals;
    private final PasswordEncoder passwords;
    private final ApplicationEventPublisher events;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WithdrawalPreview preview(long userId) {
        User user = users.findById(userId).orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
        return describe(user, withdrawals.ownedRooms(userId, false));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void withdraw(long userId, WithdrawalRequest request) {
        User user = users.findForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
        if (request.password().getBytes(StandardCharsets.UTF_8).length > 72
                || !passwords.matches(request.password(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.INVALID_PASSWORD);
        }
        List<OwnedRoom> rooms = withdrawals.ownedRooms(userId, true);
        WithdrawalPreview current = describe(user, rooms);
        if (current.liveCount() > 0) throw new BusinessException(ErrorCode.LIVE_ROOM_EXISTS);
        if (!current.confirmationToken().equals(request.confirmationToken())) {
            throw new BusinessException(ErrorCode.WITHDRAWAL_CHANGED);
        }
        withdrawals.deleteReportExports(userId);
        if (!rooms.isEmpty()) withdrawals.deleteOwnedRooms(userId);
        for (OwnedRoom room : rooms) {
            events.publishEvent(new RoomDeletedEvent(room.id()));
        }
        users.delete(user);
        events.publishEvent(new AccountWithdrawn(userId, rooms.stream().map(OwnedRoom::id).toList()));
    }

    private WithdrawalPreview describe(User user, List<OwnedRoom> rooms) {
        int ready = 0, ended = 0, live = 0, reports = 0;
        OwnedRoom liveRoom = null;
        // 건수가 같은 다른 방으로 교체된 경우에도 새로운 안내를 보여준다.
        StringBuilder signature = new StringBuilder("withdrawal-v1/").append(user.getId());
        for (OwnedRoom room : rooms) {
            signature.append('/').append(room.id()).append(':').append(room.status()).append(':').append(room.reportId());
            if (room.reportId() != null) reports++;
            switch (room.status()) {
                case READY -> ready++;
                case ENDED -> ended++;
                case LIVE -> {
                    live++;
                    liveRoom = room;
                }
            }
        }
        return new WithdrawalPreview(ready, live, ended, reports, liveRoom == null ? null : liveRoom.id(),
                liveRoom == null ? null : liveRoom.title(), confirmationToken(user, signature.toString()));
    }

    private String confirmationToken(User user, String snapshot) {
        try {
            // 계정별 비공개 키로 실제로 안내한 삭제 범위를 서명한다.
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(user.getPasswordHash().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(snapshot.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
