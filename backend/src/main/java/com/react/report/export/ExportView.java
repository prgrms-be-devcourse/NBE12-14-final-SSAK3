package com.react.report.export;

import java.time.Instant;
import java.util.List;

public record ExportView(long id, Instant createdAt, Instant expiresAt, int totalCount, int readyCount,
                         int failedCount, boolean processing, boolean expired, boolean downloadable,
                         boolean retryable, List<Item> items) {
    public record Item(long roomId, String title, String status) {}
    public record Page(List<ExportView> exports, boolean hasNext) {}
}
