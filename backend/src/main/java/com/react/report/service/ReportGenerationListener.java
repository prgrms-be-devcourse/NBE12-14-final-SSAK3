package com.react.report.service;

import com.react.ai.event.AiAnalysisFinalized;
import com.react.report.event.ReportGenerationSlotReleased;
import com.react.report.event.ReportReadinessRequested;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class ReportGenerationListener {
    private final ReportGenerationWorker worker;
    private final Executor executor;
    private final Set<Long> recoveryChecks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean refillRequested = new AtomicBoolean();

    public ReportGenerationListener(ReportGenerationWorker worker,
                                    @Qualifier("reportGenerationExecutor") Executor executor) {
        this.worker = worker;
        this.executor = executor;
    }

    @TransactionalEventListener
    public void onReceipt(ReportReadinessRequested event) {
        submit(event.roomId(), () -> worker.check(event.roomId()));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onFinalization(AiAnalysisFinalized event) {
        submit(event.roomId(), () -> worker.check(event.roomId()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSlotReleased(ReportGenerationSlotReleased event) {
        if (!refillRequested.compareAndSet(false, true)) return;
        try {
            executor.execute(this::refillIfRequested);
        } catch (RejectedExecutionException e) {
            // A busy pool's already queued room checks also consume this signal.
            log.debug("보고서 생성 풀이 가득 차 실행 중인 작업에 슬롯 보충을 맡깁니다.");
        }
    }

    private void refillIfRequested() {
        if (refillRequested.getAndSet(false)) worker.fillAvailableSlots();
    }

    public boolean submitRecovery(long roomId) {
        if (!recoveryChecks.add(roomId)) return true;
        boolean accepted = submit(roomId, () -> {
            try {
                worker.check(roomId);
            } finally {
                recoveryChecks.remove(roomId);
            }
        });
        if (!accepted) recoveryChecks.remove(roomId);
        return accepted;
    }

    private boolean submit(long roomId, Runnable check) {
        try {
            executor.execute(() -> {
                try {
                    check.run();
                } finally {
                    refillIfRequested();
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            log.warn("보고서 생성 작업 풀이 가득 차 다음 복구 주기에서 다시 확인합니다. roomId={}", roomId);
            return false;
        }
    }
}
