package com.react.report.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

@Repository
@RequiredArgsConstructor
public class ReportGenerationRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate template;
    private final ReportAttemptRepository attempts;

    public record Candidate(long reportId, long roomId, String email, boolean invalidTime, boolean ready) {}

    private static final String CANDIDATES = """
            SELECT report.id AS report_id, r.id AS room_id, host.email,
                   (r.started_at IS NULL OR r.ended_at IS NULL OR r.ended_at < r.started_at
                    OR COALESCE(f.status = 'FAILED', FALSE)) AS invalid_time,
                   (COALESCE(f.status = 'COMPLETED', FALSE) AND NOT EXISTS (
                       SELECT 1 FROM polls p WHERE p.lecture_room_id = r.id
                       AND (p.status <> 'CLOSED' OR p.closed_at IS NULL OR p.closed_total_participants IS NULL)
                   )) AS ready
            FROM lecture_reports report
            JOIN lecture_rooms r ON r.id = report.lecture_room_id
            JOIN users host ON host.id = r.host_user_id
            LEFT JOIN ai_analysis_finalizations f ON f.lecture_room_id = r.id
            WHERE r.status = 'ENDED' AND report.status = 'PENDING'
            """;

    public Optional<Candidate> pending(long roomId) {
        return jdbc.sql("""
                SELECT * FROM (%s) candidates WHERE room_id = ?
                """.formatted(CANDIDATES)).param(roomId).query(Candidate.class).optional();
    }

    public Optional<Candidate> nextReadyWithFreeSlot(long afterReportId) {
        return jdbc.sql("""
                SELECT * FROM (%s) candidates
                WHERE ready AND NOT invalid_time AND report_id > ?
                  AND EXISTS (SELECT 1 FROM report_generation_slots WHERE attempt_key IS NULL)
                ORDER BY report_id LIMIT 1
                """.formatted(CANDIDATES)).param(afterReportId).query(Candidate.class).optional();
    }

    public List<Long> readyRoomIds(int limit) {
        return jdbc.sql("""
                SELECT room_id FROM (%s) candidates
                WHERE invalid_time OR ready ORDER BY report_id LIMIT ?
                """.formatted(CANDIDATES)).param(limit).query(Long.class).list();
    }

    public List<Long> roomsAwaitingReceipt(int limit) {
        return jdbc.sql("""
                SELECT id FROM lecture_rooms WHERE report_receipt_due = TRUE AND status = 'ENDED'
                ORDER BY id LIMIT ?
                """).param(limit).query(Long.class).list();
    }

    public void failInvalidTime(long reportId) {
        jdbc.sql("""
                UPDATE lecture_reports SET status = 'FAILED', error_message = 'INVALID_LECTURE_TIME',
                       updated_at = UTC_TIMESTAMP() + INTERVAL 9 HOUR
                WHERE id = ? AND status = 'PENDING'
                """).param(reportId).update();
    }

    // MySQL releases this connection-scoped lock if the worker disconnects. A restarting
    // instance can distinguish an abandoned PROCESSING report from another live worker.
    static final String LOCK_NAME = "SHA2(CONCAT(DATABASE(), ':lecture_reports:', %s), 256)";

    public void withClaim(long reportId, Runnable generate) {
        withLock(reportId, owner -> {
            int claimed = owner.sql("""
                    UPDATE lecture_reports SET status='PROCESSING',updated_at=UTC_TIMESTAMP()+INTERVAL 9 HOUR
                    WHERE id=? AND status='PENDING'
                    AND NOT EXISTS (SELECT 1 FROM report_generation_attempts WHERE report_id=?)
                    """).params(reportId, reportId).update();
            if (claimed == 1) generate.run();
        });
    }

    public void withPendingLock(long reportId, Runnable generate) {
        withLock(reportId, owner -> {
            boolean pending = owner.sql("SELECT EXISTS(SELECT 1 FROM lecture_reports WHERE id=? AND status='PENDING')")
                    .param(reportId).query(Boolean.class).single();
            if (pending) generate.run();
        });
    }

    private void withLock(long reportId, Consumer<JdbcClient> action) {
        template.execute((ConnectionCallback<Void>) connection -> {
            var owner = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            String name = LOCK_NAME.formatted("?");
            if (!owner.sql("SELECT GET_LOCK(" + name + ", 0)").param(reportId).query(Boolean.class).single()) {
                return null;
            }
            try {
                action.accept(owner);
            } finally {
                owner.sql("SELECT RELEASE_LOCK(" + name + ")").param(reportId).query(Integer.class).single();
            }
            return null;
        });
    }

    public void failAbandonedJobs(int limit) {
        attempts.expireUnknownSnapshots(limit);
        attempts.recoverAbandonedSubmissions(limit);
        jdbc.sql("""
                UPDATE lecture_reports SET status = 'FAILED', error_message = 'GENERATION_INTERRUPTED',
                       updated_at = UTC_TIMESTAMP() + INTERVAL 9 HOUR
                WHERE status = 'PROCESSING' AND IS_FREE_LOCK(%s) = 1
                  AND NOT EXISTS (SELECT 1 FROM report_generation_attempts a
                                   WHERE a.report_id=lecture_reports.id AND a.retry_used=lecture_reports.retry_used)
                ORDER BY id LIMIT ?
                """.formatted(LOCK_NAME.formatted("id"))).param(limit).update();
    }

    public void completePending(long reportId, String content) {
        jdbc.sql("""
                UPDATE lecture_reports SET status='COMPLETED',content=CAST(? AS JSON),error_message=NULL,
                       generated_at=UTC_TIMESTAMP()+INTERVAL 9 HOUR,updated_at=UTC_TIMESTAMP()+INTERVAL 9 HOUR
                WHERE id=? AND status='PENDING'
                """).params(content, reportId).update();
    }

    public void failPending(long reportId, String reason) {
        jdbc.sql("""
                UPDATE lecture_reports SET status='FAILED',error_message=?,updated_at=UTC_TIMESTAMP()+INTERVAL 9 HOUR
                WHERE id=? AND status='PENDING'
                """).params(reason, reportId).update();
    }

    public void complete(long reportId, String content) {
        jdbc.sql("""
                UPDATE lecture_reports SET status = 'COMPLETED', content = CAST(? AS JSON),
                       generated_at = UTC_TIMESTAMP() + INTERVAL 9 HOUR, updated_at = UTC_TIMESTAMP() + INTERVAL 9 HOUR
                WHERE id = ? AND status = 'PROCESSING'
                """).params(content, reportId).update();
    }

    @Transactional
    public boolean failAiGeneration(long reportId, String reason, String diagnosticCode) {
        if (failGeneration(reportId, reason) == 0) return false;
        jdbc.sql("""
                INSERT INTO report_alert_outbox(report_id, retry_used, diagnostic_code, created_at, next_attempt_at)
                SELECT id, retry_used, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6) FROM lecture_reports WHERE id = ?
                """).params(diagnosticCode, reportId).update();
        return true;
    }

    public int failGeneration(long reportId, String reason) {
        return jdbc.sql("""
                UPDATE lecture_reports SET status = 'FAILED', error_message = ?, updated_at = UTC_TIMESTAMP() + INTERVAL 9 HOUR
                WHERE id = ? AND status = 'PROCESSING'
                """).params(reason, reportId).update();
    }
}
