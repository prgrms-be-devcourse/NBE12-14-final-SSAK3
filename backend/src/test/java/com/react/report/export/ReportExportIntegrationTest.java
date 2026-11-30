package com.react.report.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "app.report-export.worker-enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportExportIntegrationTest {
    private static final String BASE = "/api/v1/report-exports";
    private static final Path storage = Path.of(System.getProperty("java.io.tmpdir"), "report-export-" + UUID.randomUUID());
    @Autowired JdbcClient jdbc;
    @Autowired DataSource source;
    @Autowired ReportExportService exports;
    @Autowired ExportWorkerStore work;
    @Autowired ExportDownload downloads;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    Flyway flyway;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("app.report-export.directory", () -> storage.toString());
    }

    @BeforeAll
    void migrate() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("react_test");
        flyway = Flyway.configure().dataSource(source).cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
    }

    @AfterAll
    void cleanup() throws IOException {
        if (flyway != null) flyway.clean();
        if (Files.isDirectory(storage)) {
            try (var entries = Files.newDirectoryStream(storage)) {
                for (var path : entries) Files.deleteIfExists(path);
            }
            Files.deleteIfExists(storage);
        }
    }

    @Test
    void twentyReportsCanDownloadNineteenThenRetryOnlyTheMissingOne() throws Exception {
        String email = account();
        var rooms = new ArrayList<Long>();
        for (int i = 0; i < 20; i++) rooms.add(room(email, true));
        UUID key = UUID.randomUUID();
        var created = exports.create(email, key, rooms);
        long id = created.id();
        assertThat(exports.create(email, key, rooms.reversed()).id()).isEqualTo(id);
        assertThat(created.downloadable()).isFalse();
        var jobs = jdbc.sql("SELECT id FROM report_export_items WHERE export_id = ? ORDER BY id")
                .param(id).query(Long.class).list();
        var failed = work.claim(jobs.getLast()).orElseThrow();
        work.fail(failed.itemId(), failed.attempt());
        var secondTry = work.claim(failed.itemId()).orElseThrow();
        work.fail(secondTry.itemId(), secondTry.attempt());
        for (long job : jobs.subList(0, 19)) finish(work.claim(job).orElseThrow());
        var partial = exports.detail(email, id);
        assertThat(partial.readyCount()).isEqualTo(19);
        assertThat(partial.failedCount()).isOne();
        assertThat(partial.retryable()).isTrue();
        assertThat(downloadNames(email, id)).hasSize(19).doesNotHaveDuplicates();
        UUID retry = UUID.randomUUID();
        assertThat(exports.retry(email, id, retry).downloadable()).isTrue();
        assertThat(exports.retry(email, id, retry).processing()).isTrue();
        assertThat(downloadNames(email, id)).hasSize(19);
        finish(work.claim(failed.itemId()).orElseThrow());
        assertThat(exports.retry(email, id, retry).readyCount()).isEqualTo(20);
        assertThat(downloadNames(email, id)).hasSize(20).doesNotHaveDuplicates();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_items WHERE export_id=? AND attempt=1")
                .param(id).query(Integer.class).single()).isEqualTo(19);
    }

    @Test
    void staleDeliveryAndOutOfOrderCompletionCannotReplaceTheWinningFile() throws Exception {
        String email = account();
        var batch = exports.create(email, UUID.randomUUID(), List.of(room(email, true)));
        long item = jdbc.sql("SELECT id FROM report_export_items WHERE export_id=?").param(batch.id()).query(Long.class).single();
        assertThat(work.dueItems(100)).contains(item);
        assertThat(work.dueItems(100)).doesNotContain(item);
        // DB commit and broker publish are separate; an undelivered ID becomes due again.
        jdbc.sql("UPDATE report_export_items SET dispatch_after=UTC_TIMESTAMP(6) WHERE id=?").param(item).update();
        assertThat(work.dueItems(100)).contains(item);
        var old = work.claim(item).orElseThrow();
        assertThat(work.claim(item)).isEmpty();
        assertThat(work.renew(item, old.attempt())).isTrue();
        jdbc.sql("UPDATE report_export_items SET lease_until=UTC_TIMESTAMP(6) WHERE id=?").param(item).update();
        var replacement = work.claim(item).orElseThrow();
        assertThat(work.succeed(item, old.attempt(), "obsolete.pdf")).isFalse();
        assertThat(work.renew(item, old.attempt())).isFalse();
        work.fail(item, old.attempt());
        String winner = finish(replacement);
        assertThat(work.claim(item)).isEmpty();
        Files.delete(storage.resolve(winner));
        assertThatThrownBy(() -> downloads.write(email, batch.id(), new MockHttpServletResponse()))
                .hasMessageContaining("준비");
        assertThat(exports.detail(email, batch.id()).retryable()).isTrue();
        exports.retry(email, batch.id(), UUID.randomUUID());
        finish(work.claim(item).orElseThrow());
        assertThat(downloadNames(email, batch.id())).hasSize(1);
    }

    @Test
    void racingRequestsShareOneJobAndOwnersControlEveryEndpoint() throws Exception {
        String email = account();
        String other = account();
        long room = room(email, true);
        UUID key = UUID.randomUUID();
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = java.util.stream.IntStream.range(0, 2).mapToObj(n -> pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exports.create(email, key, List.of(room)).id();
            })).toList();
            var ids = new HashSet<Long>();
            for (var call : calls) ids.add(call.get(10, TimeUnit.SECONDS));
            assertThat(ids).hasSize(1);
        }
        long id = exports.history(email, 0).exports().getFirst().id();
        var anotherKey = UUID.randomUUID();
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE).with(user(other).roles("HOST"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exports").isEmpty());
        for (String path : List.of(BASE + "/" + id, BASE + "/" + id + "/download")) {
            mvc.perform(get(path).with(user(other).roles("HOST"))).andExpect(status().isForbidden());
        }
        mvc.perform(post(BASE + "/" + id + "/retry").with(user(other).roles("HOST")).with(csrf())
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("requestKey", anotherKey))))
                .andExpect(status().isForbidden());
        String request = json.writeValueAsString(Map.of("requestKey", anotherKey, "roomIds", List.of(room)));
        mvc.perform(post(BASE).with(user(email).roles("HOST")).contentType("application/json").content(request))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE).with(user(other).roles("HOST")).with(csrf()).contentType("application/json").content(request))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE).with(user(email).roles("HOST")).with(csrf()).contentType("application/json").content(request))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REPORT_EXPORT_BUSY"));
        var mixed = List.of(room(other, true), room(other, false));
        mvc.perform(post(BASE).with(user(other).roles("HOST")).with(csrf()).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("requestKey", key, "roomIds", mixed))))
                .andExpect(status().isConflict());
        assertThat(exports.history(other, 0).exports()).isEmpty();
        jdbc.sql("UPDATE report_exports SET expires_at=UTC_TIMESTAMP(6) WHERE id=?").param(id).update();
        mvc.perform(get(BASE + "/" + id + "/download").with(user(email).roles("HOST")))
                .andExpect(status().isGone());
        mvc.perform(post(BASE + "/" + id + "/retry").with(user(email).roles("HOST")).with(csrf())
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("requestKey", key))))
                .andExpect(status().isGone());
    }

    @Test
    void expiryWhileOpeningTheSecondFileCannotRemoveEitherSnapshotFile() throws Exception {
        String email = account();
        var batch = exports.create(email, UUID.randomUUID(), List.of(room(email, true), room(email, true)));
        var ids = jdbc.sql("SELECT id FROM report_export_items WHERE export_id = ? ORDER BY id")
                .param(batch.id()).query(Long.class).list();
        var fileNames = new ArrayList<String>();
        for (long item : ids) {
            String name = finish(work.claim(item).orElseThrow());
            Files.setLastModifiedTime(storage.resolve(name), FileTime.from(Instant.now().minusSeconds(7200)));
            fileNames.add(name);
        }
        var openingSecond = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var gated = new ExportFiles(storage, 0) {
            @Override
            InputStream open(String name) throws IOException {
                if (name.equals(fileNames.get(1))) {
                    openingSecond.countDown();
                    try {
                        if (!resume.await(30, TimeUnit.SECONDS)) throw new IOException("Test timed out waiting for cleanup");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                return super.open(name);
            }
        };
        var response = new MockHttpServletResponse();
        var download = new ExportDownload(exports, gated);
        try (var pool = Executors.newFixedThreadPool(2)) {
            jdbc.sql("UPDATE report_exports SET expires_at=UTC_TIMESTAMP(6) + INTERVAL 5 SECOND WHERE id=?")
                    .param(batch.id()).update();
            var transfer = pool.submit(() -> {
                download.write(email, batch.id(), response);
                return null;
            });
            try {
                assertThat(openingSecond.await(10, TimeUnit.SECONDS)).isTrue();
                // Wait for this row's server-clock expiry while the download still has only one open handle.
                jdbc.sql("""
                        SELECT SLEEP(GREATEST(0, TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(6),expires_at)) / 1000000 + 0.01)
                        FROM report_exports WHERE id = ?
                        """).param(batch.id()).query(Integer.class).single();
                pool.submit(work::expireAndClean).get(10, TimeUnit.SECONDS);
                assertThat(fileNames).allSatisfy(name -> assertThat(storage.resolve(name)).exists());
                assertThat(exports.detail(email, batch.id()).readyCount()).isEqualTo(2);
            } finally {
                resume.countDown();
            }
            transfer.get(10, TimeUnit.SECONDS);
        }
        assertThat(names(response.getContentAsByteArray())).hasSize(2);
        work.expireAndClean();
        assertThat(fileNames).allSatisfy(name -> assertThat(storage.resolve(name)).doesNotExist());
    }

    @Test
    void aDownloadStartedBeforeExpiryCanFinishWhileCleanupRuns() throws Exception {
        String email = account();
        var batch = exports.create(email, UUID.randomUUID(), List.of(room(email, true)));
        long item = jdbc.sql("SELECT id FROM report_export_items WHERE export_id=?")
                .param(batch.id()).query(Long.class).single();
        String name = finish(work.claim(item).orElseThrow());
        var response = new MockHttpServletResponse() {
            @Override
            public jakarta.servlet.ServletOutputStream getOutputStream() {
                jdbc.sql("UPDATE report_exports SET expires_at=UTC_TIMESTAMP(6) WHERE id=?").param(batch.id()).update();
                work.expireAndClean();
                return super.getOutputStream();
            }
        };
        downloads.write(email, batch.id(), response);
        assertThat(names(response.getContentAsByteArray())).hasSize(1);
        work.expireAndClean();
        assertThat(storage.resolve(name)).doesNotExist();
    }

    private String finish(ExportWorkerStore.Work job) throws IOException {
        String file = job.itemId() + "-" + job.attempt() + "-" + UUID.randomUUID() + ".pdf";
        Files.writeString(storage.resolve(file), "sample bytes " + job.itemId());
        assertThat(work.succeed(job.itemId(), job.attempt(), file)).isTrue();
        return file;
    }

    private List<String> downloadNames(String email, long id) throws IOException {
        var response = new MockHttpServletResponse();
        downloads.write(email, id, response);
        assertThat(response.getContentType()).isEqualTo("application/zip");
        return names(response.getContentAsByteArray());
    }

    private List<String> names(byte[] archive) throws IOException {
        var names = new ArrayList<String>();
        try (var input = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                assertThat(input.readAllBytes()).isNotEmpty();
                names.add(entry.getName());
            }
        }
        return names;
    }

    private String account() {
        String email = UUID.randomUUID() + "@example.test";
        jdbc.sql("INSERT INTO users(email,password_hash,name,created_at) VALUES (?,'hash','test',NOW())")
                .param(email).update();
        return email;
    }

    private long room(String email, boolean complete) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO lecture_rooms (host_user_id,title,join_code,status,created_at,started_at,ended_at)
                SELECT id,'같은 강연 / PDF',?,'ENDED',NOW(),NOW(),NOW() FROM users WHERE email = ?
                """).params(UUID.randomUUID().toString(), email).update(key, "id");
        long id = Objects.requireNonNull(key.getKey()).longValue();
        if (complete) {
            jdbc.sql("""
                    INSERT INTO lecture_reports (lecture_room_id,status,created_at,generated_at,content)
                    VALUES (?,'COMPLETED',NOW(),NOW(),JSON_OBJECT())
                    """).param(id).update();
        }
        return id;
    }
}
