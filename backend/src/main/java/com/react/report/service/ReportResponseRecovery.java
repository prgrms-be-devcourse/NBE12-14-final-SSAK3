package com.react.report.service;

import com.react.report.repository.ReportAttemptRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReportResponseRecovery {
    private static final int BATCH_SIZE = 16;
    private final ReportAttemptRepository attempts;
    private final BackgroundReportGeneration generation;
    private final BackgroundReportClient client;

    public void receiveWebhooks() {
        process(attempts.dueWebhooks(BATCH_SIZE), id -> {
            try {
                generation.receiveWebhook(id);
            } catch (BackgroundReportClient.NotFound expired) {
                // If we already know the attempt, its regular poll handles expiry.
            }
            attempts.finishWebhook(id);
        }, attempts::deferWebhook);
    }

    public void pollResponses() {
        process(attempts.dueResponses(BATCH_SIZE), generation::poll, attempts::deferResponse);
    }

    public void deleteResponses() {
        for (var id : attempts.dueDeletes(BATCH_SIZE)) {
            String remoteResult;
            try {
                client.delete(id);
                remoteResult = "deleted";
            } catch (BackgroundReportClient.NotFound alreadyDeleted) {
                remoteResult = "not_found";
            } catch (RuntimeException failure) {
                String code = failure instanceof ReportGenerationException error
                        ? error.diagnosticCode() : failure.getClass().getSimpleName();
                log.warn("보고서 외부 응답 삭제 재시도 예정. stage=openai_delete code={}", code);
                attempts.deferDelete(id);
                continue;
            }

            try {
                attempts.finishDelete(id);
            } catch (RuntimeException failure) {
                log.warn("보고서 외부 응답 삭제 재시도 예정. stage=db_finish code={} remoteResult={}",
                        failure.getClass().getSimpleName(), remoteResult);
                attempts.deferDelete(id);
            }
        }
    }

    private void process(List<String> ids, Consumer<String> action, Consumer<String> defer) {
        for (var id : ids) {
            try {
                action.accept(id);
            } catch (RuntimeException failure) {
                log.warn("보고서 외부 응답 처리 재시도 예정. type={}", failure.getClass().getSimpleName());
                defer.accept(id);
            }
        }
    }
}
