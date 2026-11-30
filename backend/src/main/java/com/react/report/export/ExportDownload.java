package com.react.report.export;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Service
@RequiredArgsConstructor
@Slf4j
public class ExportDownload {
    private final ReportExportService exports;
    private final ExportFiles files;

    private record Entry(String name, InputStream file) {}

    public void write(String email, long exportId, HttpServletResponse response) throws IOException {
        List<Entry> entries = new ArrayList<>();
        try {
            exports.prepareDownload(email, exportId, selected -> open(selected, entries));
            response.setContentType("application/zip");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"reports-" + exportId + ".zip\"");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            try (var archive = new ZipOutputStream(response.getOutputStream())) {
                archive.setLevel(Deflater.BEST_SPEED);
                for (var entry : entries) {
                    archive.putNextEntry(new ZipEntry(entry.name()));
                    entry.file().transferTo(archive);
                    archive.closeEntry();
                }
            }
        } finally {
            for (var entry : entries) {
                try {
                    entry.file().close();
                } catch (IOException e) {
                    log.warn("Could not close a report export input file", e);
                }
            }
        }
    }

    private void open(List<ReportExportService.Document> selected, List<Entry> entries) {
        boolean missing = false;
        for (var doc : selected) {
            try {
                entries.add(new Entry(entryName(doc), files.open(doc.fileName())));
            } catch (NoSuchFileException e) {
                exports.markMissing(doc.itemId(), doc.fileName());
                missing = true;
            } catch (IOException e) {
                throw new BusinessException(ErrorCode.REPORT_EXPORT_STORAGE_UNAVAILABLE);
            }
        }
        if (missing) throw new BusinessException(ErrorCode.REPORT_EXPORT_NOT_READY);
    }

    private static String entryName(ReportExportService.Document doc) {
        String title = doc.title().replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_").strip();
        int length = Math.min(48, title.codePointCount(0, title.length()));
        return doc.lectureDate().toLocalDate() + "_" + title.substring(0, title.offsetByCodePoints(0, length))
                + "_" + doc.roomId() + ".pdf";
    }
}
