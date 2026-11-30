package com.react.report.export;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ExportWorkerStore {
    private static final String DUE = """
            e.expires_at > UTC_TIMESTAMP(6) AND i.dispatch_after <= UTC_TIMESTAMP(6)
            AND (i.status = 'PENDING' OR (i.status = 'PROCESSING' AND i.lease_until <= UTC_TIMESTAMP(6)))
            """;
    private static final String CURRENT = """
            i.id = ? AND i.attempt = ? AND i.status = 'PROCESSING'
            AND i.lease_until > UTC_TIMESTAMP(6) AND e.expires_at > UTC_TIMESTAMP(6)
            """;
    private final JdbcClient jdbc;
    private final ExportFiles files;
    private final TransactionTemplate transactions;

    public record Work(long itemId, long attempt, String title, Instant startedAt, Instant generatedAt, String content) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Long> dueItems(int limit) {
        var ids = jdbc.sql("""
                SELECT i.id FROM report_export_items i JOIN report_exports e ON e.id = i.export_id
                WHERE
                """ + DUE + " ORDER BY i.dispatch_after, i.id LIMIT ? FOR UPDATE OF i SKIP LOCKED")
                .param(limit).query(Long.class).list();
        if (!ids.isEmpty()) {
            jdbc.sql("""
                    UPDATE report_export_items SET dispatch_after = UTC_TIMESTAMP(6) + INTERVAL 30 SECOND
                    WHERE id IN (:ids)
                    """).param("ids", ids).update();
        }
        return ids;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Work> claim(long itemId) {
        int changed = jdbc.sql("""
                UPDATE report_export_items i JOIN report_exports e ON e.id = i.export_id
                SET i.status = 'PROCESSING', i.attempt = i.attempt + 1, i.lease_until = UTC_TIMESTAMP(6) + INTERVAL 2 MINUTE
                WHERE i.id = ? AND e.expires_at > UTC_TIMESTAMP(6)
                    AND (i.status = 'PENDING' OR (i.status = 'PROCESSING' AND i.lease_until <= UTC_TIMESTAMP(6)))
                """).param(itemId).update();
        if (changed == 0) return Optional.empty();
        return jdbc.sql("""
                SELECT i.id, i.attempt, r.title, COALESCE(r.started_at, r.created_at), p.generated_at, p.content
                FROM report_export_items i JOIN lecture_reports p ON p.id = i.report_id
                JOIN lecture_rooms r ON r.id = p.lecture_room_id WHERE i.id = ?
                """).param(itemId).query((rs, n) -> new Work(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        lectureTime(rs.getObject(4, LocalDateTime.class)), lectureTime(rs.getObject(5, LocalDateTime.class)),
                        rs.getString(6))).optional();
    }

    private static Instant lectureTime(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.ofHours(9));
    }

    public boolean renew(long itemId, long attempt) {
        return jdbc.sql("""
                UPDATE report_export_items i JOIN report_exports e ON e.id = i.export_id
                SET i.lease_until = UTC_TIMESTAMP(6) + INTERVAL 2 MINUTE WHERE
                """ + CURRENT).params(itemId, attempt).update() == 1;
    }

    public boolean succeed(long itemId, long attempt, String fileName) {
        return jdbc.sql("""
                UPDATE report_export_items i JOIN report_exports e ON e.id = i.export_id
                SET i.status = 'READY', i.file_name = ?, i.lease_until = NULL WHERE
                """ + CURRENT).params(fileName, itemId, attempt).update() == 1;
    }

    public void fail(long itemId, long attempt) {
        // Split the two outcomes: multi-table UPDATE does not guarantee assignment order in MySQL.
        int retry = jdbc.sql("""
                UPDATE report_export_items i JOIN report_exports e ON e.id = i.export_id
                SET i.status = 'PENDING', i.failure_count = 1, i.lease_until = NULL, i.dispatch_after = UTC_TIMESTAMP(6)
                WHERE i.failure_count = 0 AND
                """ + CURRENT).params(itemId, attempt).update();
        if (retry == 0) {
            jdbc.sql("""
                    UPDATE report_export_items i JOIN report_exports e ON e.id = i.export_id
                    SET i.status = 'FAILED', i.lease_until = NULL WHERE
                    """ + CURRENT).params(itemId, attempt).update();
        }
    }

    public void expireAndClean() {
        var expired = jdbc.sql("""
                SELECT e.id FROM report_exports e WHERE e.expires_at <= UTC_TIMESTAMP(6)
                AND EXISTS (SELECT 1 FROM report_export_items i WHERE i.export_id = e.id AND i.file_name IS NOT NULL)
                ORDER BY e.id LIMIT 10
                """).query(Long.class).list();
        if (!expired.isEmpty()) transactions.executeWithoutResult(tx -> {
            var locked = jdbc.sql("""
                    SELECT id FROM report_exports WHERE id IN (:ids) AND expires_at <= UTC_TIMESTAMP(6)
                    FOR UPDATE SKIP LOCKED
                    """).param("ids", expired).query(Long.class).list();
            if (locked.isEmpty()) return;
            var names = jdbc.sql("""
                    SELECT file_name FROM report_export_items WHERE export_id IN (:expired) AND file_name IS NOT NULL
                    """).param("expired", locked).query(String.class).list();
            for (String name : names) {
                if (files.remove(name)) {
                    jdbc.sql("UPDATE report_export_items SET file_name = NULL WHERE export_id IN (:expired) AND file_name = :name")
                            .param("expired", locked).param("name", name).update();
                }
            }
        });
        files.visitOldFiles(this::removeOrphans);
    }

    private record Stored(long id, long attempt, String fileName, boolean active) {}

    private void removeOrphans(List<ExportFiles.Candidate> batch) {
        transactions.executeWithoutResult(tx -> {
            // 만료된 신청도 DB가 가리키는 파일은 전용 만료 처리만 제거한다.
            var ids = batch.stream().map(ExportFiles.Candidate::itemId).distinct().toList();
            Map<Long, Stored> referenced = jdbc.sql("""
                    SELECT i.id, i.attempt, i.file_name, i.status = 'PROCESSING' AND i.lease_until > UTC_TIMESTAMP(6)
                        AND e.expires_at > UTC_TIMESTAMP(6) AS active
                    FROM report_export_items i JOIN report_exports e ON e.id = i.export_id
                    WHERE i.id IN (:ids) FOR SHARE OF i
                    """).param("ids", ids).query((rs, n) -> new Stored(rs.getLong(1), rs.getLong(2),
                            rs.getString(3), rs.getBoolean(4))).list().stream()
                    .collect(Collectors.toMap(Stored::id, Function.identity()));
            for (var candidate : batch) {
                var stored = referenced.get(candidate.itemId());
                if (stored != null && (candidate.name().equals(stored.fileName())
                        || (stored.active() && stored.attempt() == candidate.attempt()))) continue;
                files.remove(candidate.name());
            }
        });
    }
}
