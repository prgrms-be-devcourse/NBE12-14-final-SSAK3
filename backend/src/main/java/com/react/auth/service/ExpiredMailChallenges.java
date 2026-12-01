package com.react.auth.service;

import com.react.auth.repository.MailChallengeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@Profile("!test")
@RequiredArgsConstructor
class ExpiredMailChallenges {
    private final MailChallengeRepository challenges;

    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
    public void purge() {
        challenges.purgeExpired();
    }
}
