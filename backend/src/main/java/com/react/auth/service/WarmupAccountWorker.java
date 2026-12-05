package com.react.auth.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

@Slf4j
@Configuration(proxyBeanMethods = false)
@Profile("prod")
@RequiredArgsConstructor
public class WarmupAccountWorker {

    private static final Path DIRECTORY = Path.of("/app/.warmup-control");
    private static final Path REQUEST = DIRECTORY.resolve("request");
    private static final Path RESPONSE = DIRECTORY.resolve("response");
    private static final Path TEMP_RESPONSE = DIRECTORY.resolve("response.tmp");

    private final WarmupAccountService accounts;

    @Bean(name = "warmupAccountTaskScheduler")
    public static ThreadPoolTaskScheduler warmupAccountTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("warmup-account-");
        return scheduler;
    }

    @Scheduled(
            fixedDelay = 1000,
            scheduler = "warmupAccountTaskScheduler"
    )
    public void process() {
        if (!Files.isRegularFile(REQUEST)) {
            return;
        }

        try {
            List<String> lines = Files.readAllLines(REQUEST);

            if (lines.size() != 4
                    || !lines.getFirst().matches("[a-f0-9]{24}")) {
                log.warn("잘못된 예열 계정 관리 요청을 폐기합니다.");
                Files.deleteIfExists(REQUEST);
                return;
            }

            String requestId = lines.get(0);

            // 응답 기록 후 요청 파일 삭제에 실패한 경우 중복 실행을 방지한다.
            if (Files.isRegularFile(RESPONSE)
                    && Files.readString(RESPONSE).startsWith(requestId + " ")) {
                Files.deleteIfExists(REQUEST);
                return;
            }

            String result;

            try {
                long value = switch (lines.get(1)) {
                    case "create" -> accounts.create(lines.get(2), lines.get(3));
                    case "cleanup" -> accounts.cleanup(lines.get(2), lines.get(3));
                    default -> throw new IllegalArgumentException(
                            "지원하지 않는 예열 계정 관리 명령입니다."
                    );
                };

                result = requestId + " OK " + value;

            } catch (RuntimeException e) {
                // 이메일 및 비밀번호가 로그에 노출되지 않도록 한다.
                log.warn(
                        "예열 계정 관리 실패: type={}",
                        e.getClass().getSimpleName()
                );

                result = requestId + " ERROR";
            }

            Files.writeString(TEMP_RESPONSE, result + "\n");

            Files.move(
                    TEMP_RESPONSE,
                    RESPONSE,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );

            Files.deleteIfExists(REQUEST);

        } catch (IOException e) {
            log.warn("예열 계정 관리 파일 처리 실패: type={}",
                    e.getClass().getSimpleName());
        }
    }
}