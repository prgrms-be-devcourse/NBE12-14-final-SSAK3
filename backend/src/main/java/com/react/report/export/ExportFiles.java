package com.react.report.export;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Component
@Slf4j
public class ExportFiles {
    private static final Pattern ATTEMPT_NAME = Pattern.compile(
            "([0-9]{1,18})-([0-9]{1,18})-[0-9a-fA-F-]{36}\\.(?:pdf(?:\\.part)?|part)");
    private final Path root;
    private final long minimumBytes;

    public ExportFiles(@Value("${app.report-export.directory:./data/report-exports}") Path root,
                       @Value("${app.report-export.min-free-bytes:134217728}") long minimumBytes) {
        this.root = root.toAbsolutePath().normalize();
        this.minimumBytes = minimumBytes;
    }

    public Path root() {
        return root;
    }

    void requireSpace() {
        try {
            Files.createDirectories(root);
            if (Files.getFileStore(root).getUsableSpace() >= minimumBytes) return;
            log.warn("Insufficient disk space for report PDF exports");
        } catch (IOException e) {
            log.warn("Cannot access report PDF storage", e);
        }
        throw new BusinessException(ErrorCode.REPORT_EXPORT_STORAGE_UNAVAILABLE);
    }

    private Path file(String name) {
        if (name == null || !ATTEMPT_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid export file name");
        }
        return root.resolve(name);
    }

    InputStream open(String name) throws IOException {
        return Files.newInputStream(file(name), LinkOption.NOFOLLOW_LINKS);
    }

    boolean remove(String name) {
        try {
            Files.deleteIfExists(file(name));
            return true;
        } catch (IOException e) {
            log.warn("Unable to remove an export file; cleanup will retry", e);
            return false;
        }
    }

    record Candidate(long itemId, long attempt, String name) {}

    void visitOldFiles(Consumer<List<Candidate>> batch) {
        if (!Files.isDirectory(root)) return;
        Instant cutoff = Instant.now().minus(Duration.ofHours(1));
        var candidates = new ArrayList<Candidate>(128);
        try (var entries = Files.newDirectoryStream(root)) {
            for (var path : entries) {
                String name = path.getFileName().toString();
                var match = ATTEMPT_NAME.matcher(name);
                if (match.matches() && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                    candidates.add(new Candidate(Long.parseLong(match.group(1)), Long.parseLong(match.group(2)), name));
                    if (candidates.size() == 128) {
                        batch.accept(List.copyOf(candidates));
                        candidates.clear();
                    }
                }
            }
            if (!candidates.isEmpty()) batch.accept(List.copyOf(candidates));
        } catch (IOException e) {
            log.warn("Unable to finish report export file cleanup", e);
        }
    }
}
