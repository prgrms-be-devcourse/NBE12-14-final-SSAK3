package com.react.auth.security;

import com.react.auth.event.AccountWithdrawn;
import com.react.auth.event.PasswordChanged;
import com.react.auth.repository.UserRepository;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** 단일 서버에서 같은 강연자의 모든 로그인과 해당 HTTP 세션의 WebSocket을 함께 폐기한다. */
@Component
@RequiredArgsConstructor
public class HostSessions {
    static final String ATTRIBUTE = HostSessions.class.getName();

    private final UserRepository users;
    private final Map<Long, Account> accounts = new HashMap<>();

    public void bind(HttpSession session, long userId) {
        synchronized (session) {
            Binding binding;
            synchronized (accounts) {
                Account account = accounts.computeIfAbsent(userId, Account::new);
                binding = new Binding(account, session);
                account.sessions.add(binding);
            }
            session.setAttribute(ATTRIBUTE, binding);
            // 비밀번호 검증과 세션 등록 사이에 탈퇴가 커밋된 경우도 잡는다.
            if (!users.existsById(userId)) {
                session.removeAttribute(ATTRIBUTE);
                throw new BusinessException(ErrorCode.UNAUTHENTICATED);
            }
        }
    }

    @TransactionalEventListener
    public void revoke(AccountWithdrawn event) {
        revokeSessions(event.userId());
    }

    @TransactionalEventListener
    public void revoke(PasswordChanged event) {
        revokeSessions(event.userId());
    }

    private void revokeSessions(long userId) {
        List<Binding> sessions;
        synchronized (accounts) {
            Account account = accounts.remove(userId);
            if (account == null) return;
            account.withdrawn = true;
            sessions = List.copyOf(account.sessions);
        }
        for (Binding binding : sessions) {
            synchronized (binding.session) {
                try {
                    // 이벤트가 처리되는 동안 다른 계정으로 전환한 세션은 보존한다.
                    if (binding.session.getAttribute(ATTRIBUTE) == binding) binding.session.invalidate();
                } catch (IllegalStateException ignored) {
                    // 만료 또는 동시 로그아웃이 먼저 완료됐다.
                }
            }
        }
    }

    static final class Account {
        final long userId;
        final ReentrantReadWriteLock requests = new ReentrantReadWriteLock(true);
        final Set<Binding> sessions = new HashSet<>();
        int inFlight;
        volatile boolean withdrawn;

        Account(long userId) {
            this.userId = userId;
        }
    }

    final class Binding implements HttpSessionBindingListener {
        final Account account;
        final HttpSession session;

        Binding(Account account, HttpSession session) {
            this.account = account;
            this.session = session;
        }

        Lock enter(boolean withdrawal) {
            synchronized (accounts) {
                if (account.withdrawn || !account.sessions.contains(this)) return null;
                account.inFlight++;
            }
            Lock lock = withdrawal ? account.requests.writeLock() : account.requests.readLock();
            lock.lock();
            return lock;
        }

        void leave(Lock lock) {
            lock.unlock();
            synchronized (accounts) {
                account.inFlight--;
                removeIfIdle();
            }
        }

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            synchronized (accounts) {
                account.sessions.remove(this);
                removeIfIdle();
            }
        }

        private void removeIfIdle() {
            if (account.sessions.isEmpty() && account.inFlight == 0) accounts.remove(account.userId, account);
        }
    }
}
