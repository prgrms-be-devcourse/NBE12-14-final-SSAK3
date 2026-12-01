package com.react.auth.service;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class AccountMailer {
    private final ObjectProvider<JavaMailSender> senders;
    private final String from;
    private final ThreadPoolExecutor recoveryQueue = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100), Thread.ofPlatform().name("account-mail-", 0).factory());

    public AccountMailer(ObjectProvider<JavaMailSender> senders, @Value("${app.auth.mail-from:}") String from) {
        this.senders = senders;
        this.from = from;
    }

    public void requireConfigured() {
        JavaMailSender sender = senders.getIfAvailable();
        if (sender == null || !StringUtils.hasText(from)
                || (sender instanceof JavaMailSenderImpl smtp && !StringUtils.hasText(smtp.getHost()))) {
            throw new BusinessException(ErrorCode.MAIL_UNAVAILABLE);
        }
    }

    public void send(String email, String subject, String body) {
        requireConfigured();
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject("[RE:ACT] " + subject);
        message.setText(body);
        try {
            senders.getObject().send(message);
        } catch (MailException failure) {
            // SMTP 예외에는 수신 주소나 인증 정보가 있을 수 있다.
            log.warn("계정 메일 발송 실패");
            throw new BusinessException(ErrorCode.MAIL_UNAVAILABLE);
        }
    }

    // 복구 요청의 HTTP 응답 시간이 가입 여부별 SMTP 왕복 시간에 의존하지 않게 한다.
    public void sendRecoveryAfterCommit(String email, String subject, String body) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    recoveryQueue.execute(() -> {
                        if (body == null) return;
                        try {
                            send(email, subject, body);
                        } catch (BusinessException ignored) {
                            // SMTP 오류는 send에서 개인정보 없이 기록한다.
                        }
                    });
                } catch (RejectedExecutionException full) {
                    throw new BusinessException(ErrorCode.MAIL_UNAVAILABLE);
                }
            }
        });
    }

    @PreDestroy
    void close() {
        recoveryQueue.shutdown();
    }
}
