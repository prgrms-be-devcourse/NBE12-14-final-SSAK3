package com.react.report.export;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReportExportService {
    private final JdbcClient jdbc;
    private final ExportFiles files;

    private record Header(long id, long host, Instant created, Instant expires, boolean expired, boolean retried) {}
    record Document(long itemId, long exportId, long roomId, String title, String status, String fileName,
                    LocalDateTime lectureDate) {
        ExportView.Item view() {
            return new ExportView.Item(roomId, title, status);
        }
    }
    private record Selected(long room, long owner, String roomStatus, String reportStatus, Long report) {}

    private static final String HEADERS = """
            SELECT e.id, e.host_user_id, e.created_at, e.expires_at, e.expires_at <= UTC_TIMESTAMP(6) AS expired,
                   EXISTS (SELECT 1 FROM report_export_retries r WHERE r.export_id = e.id) AS retried
            FROM report_exports e
            """;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ExportView create(String email, UUID key, List<Long> roomIds) {
        if (key == null || roomIds == null || roomIds.isEmpty() || roomIds.size() > 20
                || roomIds.stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(roomIds).size() != roomIds.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        long host = host(email, true);
        var previous = jdbc.sql(HEADERS + " WHERE e.host_user_id = ? AND e.request_key = ?")
                .params(host, key.toString()).query(ReportExportService::header).optional();
        if (previous.isPresent()) {
            var result = view(previous.get(), documents(List.of(previous.get().id())));
            var priorRooms = result.items().stream().map(ExportView.Item::roomId).collect(Collectors.toSet());
            if (!priorRooms.equals(new HashSet<>(roomIds))) throw new BusinessException(ErrorCode.CONFLICT);
            return result;
        }
        var selected = jdbc.sql("""
                SELECT r.id, r.host_user_id, r.status, p.status, p.id
                FROM lecture_rooms r LEFT JOIN lecture_reports p ON p.lecture_room_id = r.id
                WHERE r.id IN (:ids) ORDER BY r.id
                """).param("ids", roomIds).query((rs, n) -> new Selected(rs.getLong(1), rs.getLong(2),
                        rs.getString(3), rs.getString(4), rs.getObject(5, Long.class))).list();
        if (selected.size() != roomIds.size()) throw new BusinessException(ErrorCode.ROOM_NOT_FOUND);
        if (selected.stream().anyMatch(r -> r.owner() != host)) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (selected.stream().anyMatch(r -> !"ENDED".equals(r.roomStatus()) || !"COMPLETED".equals(r.reportStatus()))) {
            throw new BusinessException(ErrorCode.REPORT_EXPORT_NOT_READY);
        }
        requireIdle(host);
        files.requireSpace();
        var generated = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO report_exports (host_user_id, request_key, created_at, expires_at)
                VALUES (?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6) + INTERVAL 24 HOUR)
                """).params(host, key.toString()).update(generated, "id");
        long exportId = Objects.requireNonNull(generated.getKey()).longValue();
        for (var report : selected) {
            jdbc.sql("""
                    INSERT INTO report_export_items (export_id, report_id, dispatch_after)
                    VALUES (?, ?, UTC_TIMESTAMP(6))
                    """).params(exportId, report.report()).update();
        }
        return detail(host, exportId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ExportView retry(String email, long exportId, UUID key) {
        if (key == null) throw new BusinessException(ErrorCode.INVALID_INPUT);
        long host = host(email, true);
        var header = requireOwned(host, exportId);
        requireUnexpired(header);
        var previous = jdbc.sql("SELECT 1 FROM report_export_retries WHERE export_id = ? AND request_key = ?")
                .params(exportId, key.toString()).query(Integer.class).optional();
        if (previous.isPresent()) return detail(host, exportId);
        requireIdle(host);
        files.requireSpace();
        int changed = jdbc.sql("""
                UPDATE report_export_items SET status = 'PENDING', failure_count = 0,
                    dispatch_after = UTC_TIMESTAMP(6) WHERE export_id = ? AND status = 'FAILED'
                """).param(exportId).update();
        if (changed == 0) throw new BusinessException(ErrorCode.CONFLICT);
        jdbc.sql("INSERT INTO report_export_retries (export_id, request_key) VALUES (?, ?)")
                .params(exportId, key.toString()).update();
        return detail(host, exportId);
    }

    public ExportView.Page history(String email, int page) {
        if (page < 0) throw new BusinessException(ErrorCode.INVALID_INPUT);
        var headers = jdbc.sql(HEADERS + " WHERE e.host_user_id = ? ORDER BY e.id DESC LIMIT 11 OFFSET ?")
                .params(host(email, false), 10L * page).query(ReportExportService::header).list();
        if (headers.isEmpty()) return new ExportView.Page(List.of(), false);
        var visible = headers.stream().limit(10).toList();
        Map<Long, List<Document>> grouped = documents(visible.stream().map(Header::id).toList()).stream()
                .collect(Collectors.groupingBy(Document::exportId));
        return new ExportView.Page(visible.stream().map(h -> view(h, grouped.get(h.id()))).toList(), headers.size() > 10);
    }

    public ExportView detail(String email, long id) {
        return detail(host(email, false), id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = BusinessException.class)
    public void prepareDownload(String email, long exportId, Consumer<List<Document>> openFiles) {
        // 만료 정리와 파일 열기를 조율한다. ZIP 전송은 이 짧은 트랜잭션이 끝난 뒤 진행한다.
        jdbc.sql("SELECT id FROM report_exports WHERE id = ? FOR SHARE").param(exportId)
                .query(Long.class).optional().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        var header = requireOwned(host(email, false), exportId);
        requireUnexpired(header);
        var docs = documents(List.of(exportId));
        if (!view(header, docs).downloadable()) throw new BusinessException(ErrorCode.REPORT_EXPORT_NOT_READY);
        openFiles.accept(docs.stream().filter(doc -> "READY".equals(doc.status())).toList());
    }

    @Transactional
    public void markMissing(long itemId, String fileName) {
        jdbc.sql("""
                UPDATE report_export_items SET status = 'FAILED', file_name = NULL
                WHERE id = ? AND status = 'READY' AND file_name = ?
                """).params(itemId, fileName).update();
    }

    private ExportView detail(long host, long id) {
        return view(requireOwned(host, id), documents(List.of(id)));
    }

    private Header requireOwned(long host, long id) {
        var header = jdbc.sql(HEADERS + " WHERE e.id = ?").param(id).query(ReportExportService::header).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (header.host() != host) throw new BusinessException(ErrorCode.FORBIDDEN);
        return header;
    }

    private static void requireUnexpired(Header header) {
        if (header.expired()) throw new BusinessException(ErrorCode.REPORT_EXPORT_EXPIRED);
    }

    private long host(String email, boolean lock) {
        // 신청과 재시도는 같은 강연자의 행에서 직렬화해 동시에 하나만 진행하게 한다.
        return jdbc.sql("SELECT id FROM users WHERE email = ?" + (lock ? " FOR UPDATE" : ""))
                .param(email).query(Long.class).optional().orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    }

    private void requireIdle(long host) {
        boolean busy = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM report_exports e JOIN report_export_items i ON i.export_id = e.id
                WHERE e.host_user_id = ? AND e.expires_at > UTC_TIMESTAMP(6) AND i.status IN ('PENDING','PROCESSING'))
                """).param(host).query(Boolean.class).single();
        if (busy) throw new BusinessException(ErrorCode.REPORT_EXPORT_BUSY);
    }

    private static Header header(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Header(rs.getLong("id"), rs.getLong("host_user_id"),
                rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getBoolean("expired"), rs.getBoolean("retried"));
    }

    private List<Document> documents(List<Long> ids) {
        return jdbc.sql("""
                SELECT i.id, i.export_id, r.id, r.title, i.status, i.file_name, COALESCE(r.ended_at, r.created_at)
                FROM report_export_items i JOIN lecture_reports p ON p.id = i.report_id
                JOIN lecture_rooms r ON r.id = p.lecture_room_id WHERE i.export_id IN (:ids) ORDER BY i.id
                """).param("ids", ids).query((rs, n) -> new Document(rs.getLong(1), rs.getLong(2),
                        rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getObject(7, LocalDateTime.class))).list();
    }

    private static ExportView view(Header h, List<Document> docs) {
        int ready = 0, failed = 0;
        var items = new ArrayList<ExportView.Item>(docs.size());
        for (var doc : docs) {
            items.add(doc.view());
            if ("READY".equals(doc.status())) ready++;
            if ("FAILED".equals(doc.status())) failed++;
        }
        boolean processing = !h.expired() && ready + failed < docs.size();
        boolean downloadable = !h.expired() && ready > 0 && (!processing || h.retried());
        return new ExportView(h.id(), h.created(), h.expires(), docs.size(), ready, failed, processing, h.expired(),
                downloadable, !h.expired() && !processing && failed > 0, List.copyOf(items));
    }
}
