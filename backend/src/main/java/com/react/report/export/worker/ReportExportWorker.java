package com.react.report.export.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.report.export.ExportFiles;
import com.react.report.export.ExportWorkerStore;
import com.react.report.export.ExportWorkerStore.Work;
import com.react.report.export.pdf.PdfReportRenderer;
import com.react.report.service.LessonSheetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "app.report-export.worker-enabled", havingValue = "true", matchIfMissing = true)
class ReportExportWorker {
    private final ExportWorkerStore store;
    private final ExportFiles files;
    private final ReportExportQueue queue;
    private final PdfReportRenderer renderer;
    private final LessonSheetService lessonSheets;
    private final ObjectMapper mapper;
    private volatile Lease activeLease;

    @Scheduled(scheduler = "pdfExportMaintenance", fixedDelay = 2000)
    void dispatch() {
        for (long itemId : store.dueItems(50)) queue.publish(itemId);
    }

    @Scheduled(scheduler = "pdfExportConsumer", fixedDelay = 250)
    void consume() {
        var delivery = queue.next();
        if (delivery == null) return;
        store.claim(delivery.itemId()).ifPresent(this::convert);
        // If a different worker holds the lease, MySQL can re-dispatch the item when it expires.
        queue.acknowledge(delivery);
    }

    private void convert(Work work) {
        activeLease = new Lease(work.itemId(), work.attempt());
        String name = work.itemId() + "-" + work.attempt() + "-" + UUID.randomUUID() + ".pdf";
        Path output = files.root().resolve(name);
        Path partial = output.resolveSibling(name + ".part");
        try {
            try {
                Files.createDirectories(files.root());
                var content = mapper.readTree(work.content());
                var sheet = lessonSheets.forReport(content);
                renderer.render(work.title(), work.startedAt(), work.generatedAt(), content, sheet, partial);
                Files.move(partial, output);
            } catch (IOException | RuntimeException e) {
                log.warn("PDF conversion failed for item {} on attempt {} ({})",
                        work.itemId(), work.attempt(), e.getClass().getSimpleName());
                store.fail(work.itemId(), work.attempt());
                return;
            }
            // On an uncertain DB commit keep the immutable file for reconciliation/cleanup.
            if (!store.succeed(work.itemId(), work.attempt(), name)) discard(output);
        } finally {
            activeLease = null;
            discard(partial);
        }
    }

    @Scheduled(scheduler = "pdfExportHeartbeat", fixedDelay = 20000)
    void renew() {
        Lease lease = activeLease;
        if (lease != null) {
            store.renew(lease.itemId(), lease.attempt());
        }
    }

    @Scheduled(scheduler = "pdfExportMaintenance", initialDelay = 60000, fixedDelay = 60000)
    void cleanup() {
        store.expireAndClean();
    }

    private void discard(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Could not clean up PDF attempt file {}", path.getFileName());
        }
    }

    private record Lease(long itemId, long attempt) {}
}
