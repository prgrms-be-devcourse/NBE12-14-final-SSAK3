package com.react.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.ai.domain.AiAnalysisBatchStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * opt-in 실제 JVM 종료 검증. 기존 react/react_test에 절대 연결하지 않는다.
 * 실행: RUN_AI_SHUTDOWN_TEST=true AI_SHUTDOWN_JDBC_*=... ./gradlew test --tests ...
 */
@EnabledIfEnvironmentVariable(named = "RUN_AI_SHUTDOWN_TEST", matches = "true")
class AiShutdownRecoveryProcessIntegrationTest {
    // 자식 JVM의 Asia/Seoul system Clock으로도 완전히 끝난 30초 구간 하나만 만들 수 있는 기준이다.
    private static final LocalDateTime START = LocalDateTime.now(ZoneId.of("Asia/Seoul"))
            .minusSeconds(35).withNano(0);
    private static final String URL = required("AI_SHUTDOWN_JDBC_URL");
    private static final String USER = required("AI_SHUTDOWN_JDBC_USERNAME");
    private static final String PASSWORD = required("AI_SHUTDOWN_JDBC_PASSWORD");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<Process> children = new ArrayList<>();

    @BeforeAll
    static void migrateOnlyDedicatedDatabase() throws Exception {
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD);
             var statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT DATABASE()")) {
            result.next();
            String database = result.getString(1);
            assertThat(database).startsWith("react_ai_shutdown_verify_")
                    .isNotIn("react", "react_test");
        }
        Flyway.configure().dataSource(URL, USER, PASSWORD).load().migrate();
    }

    @AfterEach
    void stopOnlyChildrenStartedByThisTest() throws Exception {
        for (Process child : children) {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("테스트가 시작한 자식 JVM 종료").isTrue();
            }
        }
    }

    @Test
    void SIGTERM_중_진행된_Gemini_호출은_드레인되고_재시작_후_중복호출하지_않는다() throws Exception {
        Path directory = runDirectory();
        Room room = liveRoom("term-single");
        message(room, "Redis 연결은 왜 실패하나요?", START.plusSeconds(1));
        try (FakeGemini server = new FakeGemini(1)) {
            Process first = start(directory.resolve("term-single.log"), server);
            await(server.entered, "첫 Gemini 요청");
            await(() -> analysisStatusOrNull(room) != null,
                    "대상 분석 행 생성(roomId=" + room.id + ", windowStart=" + START + ", waited=45s)");
            long began = System.nanoTime();
            first.destroy();
            server.release();
            assertThat(first.waitFor(30, TimeUnit.SECONDS)).as("SIGTERM 후 JVM 종료").isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(70));
            await(() -> "COMPLETED".equals(analysisStatusOrNull(room)),
                    "SIGTERM 이전에 시작된 분석 완료(roomId=" + room.id + ", windowStart=" + START + ", waited=45s)");
            assertThat(server.calls()).isEqualTo(1);
            assertThat(topicMessageLinks(room)).isEqualTo(1);
            assertThat(distinctTopicMessageLinks(room)).isEqualTo(1);
            assertThat(log(directory.resolve("term-single.log"))).contains("AI 분석 종료 드레인을 시작합니다");

            Process second = start(directory.resolve("term-single-restart.log"), server);
            Thread.sleep(800);
            second.destroy();
            assertThat(second.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(server.calls()).as("완료 분석은 재시작 후 Gemini 재호출 금지").isEqualTo(1);
        }
    }

    @Test
    void SIGTERM_중_Executor_큐_대기_방은_호출하지_않고_재시작_후_처리한다() throws Exception {
        Path directory = runDirectory();
        List<Room> rooms = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Room room = liveRoom("queue-" + i);
            message(room, "강연방 " + i + " 질문입니다?", START.plusSeconds(1));
            rooms.add(room);
        }
        try (FakeGemini server = new FakeGemini(2)) {
            Process first = start(directory.resolve("queue.log"), server);
            await(server.entered, "Worker 두 개의 Gemini 요청");
            assertThat(server.calls()).isEqualTo(2);
            long began = System.nanoTime();
            first.destroy();
            server.release();
            assertThat(first.waitFor(30, TimeUnit.SECONDS)).isTrue();
            long shutdownMillis = Duration.ofNanos(System.nanoTime() - began).toMillis();
            System.out.println("AI shutdown queue scenario SIGTERM elapsedMs=" + shutdownMillis);
            assertThat(shutdownMillis).isLessThan(Duration.ofSeconds(70).toMillis());
            assertThat(server.calls()).as("Gate 이후 큐 작업은 호출하지 않음").isEqualTo(2);
            List<Room> completedBeforeRestart = rooms.stream()
                    .filter(room -> "COMPLETED".equals(analysisStatusOrNull(room))).toList();
            assertThat(completedBeforeRestart).as("Worker가 처리한 두 방").hasSize(2);
            assertThat(rooms.stream().filter(room -> analysisStatusOrNull(room) == null).toList())
                    .as("Executor 큐 대기 네 방은 분석 행도 만들지 않음").hasSize(4);

            Process second = start(directory.resolve("queue-restart.log"), server);
            await(() -> rooms.stream().allMatch(room -> "COMPLETED".equals(analysisStatusOrNull(room))),
                    "재시작 후 여섯 방의 분석 행 생성 및 완료");
            second.destroy();
            assertThat(second.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(server.calls()).as("기존 두 호출 + 큐 대기 네 방").isEqualTo(6);
            for (Room room : rooms) {
                assertThat(requireAnalysisStatus(room, "재시작 후 최종 검증")).isEqualTo("COMPLETED");
                assertThat(analysisCount(room)).isEqualTo(1);
                assertThat(topicGroupCount(room)).isEqualTo(1);
                assertThat(llmUsageCount(room)).isEqualTo(1);
            }
        }
    }

    @Test
    void 첫_batch_완료_후_SIGKILL이면_완료_batch는_보존하고_미완료_batch만_재개한다() throws Exception {
        Path directory = runDirectory();
        Room room = liveRoom("batch-kill");
        for (int i = 0; i < 101; i++) message(room, "서로 다른 질문 " + i + "?", START.plusSeconds(1));
        try (FakeGemini server = new FakeGemini(0)) {
            // 두 번째 요청만 대기시켜 batch 0 결과가 실제 DB에 커밋된 뒤 SIGKILL을 보낸다.
            server.blockFromCall(2);
            Process first = start(directory.resolve("batch-kill.log"), server);
            await(() -> completedBatchCount(room) == 1 && server.calls() >= 2, "첫 batch 결과 저장과 두 번째 요청 시작");
            first.destroyForcibly();
            assertThat(first.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(completedBatchCount(room)).isEqualTo(1);
            server.release();

            Process second = start(directory.resolve("batch-kill-restart.log"), server);
            await(() -> "COMPLETED".equals(analysisStatusOrNull(room)), "배치 분석 행 생성 및 최종 완료");
            second.destroy();
            assertThat(second.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(completedBatchCount(room)).isEqualTo(2);
            assertThat(batchStatuses(room)).containsExactly("COMPLETED", "COMPLETED");
            assertThat(topicMessageLinks(room)).isEqualTo(101);
            assertThat(distinctTopicMessageLinks(room)).isEqualTo(101);
            // kill 전에 외부로 도달한 두 번째 호출은 재실행될 수 있으나 완료된 첫 batch는 다시 호출되지 않는다.
            assertThat(server.firstBatchCalls()).isEqualTo(1);
        }
    }

    @Test
    void 미리준비한_단일_PENDING은_재시작_후_동일_분석행으로_재개한다() throws Exception {
        Path directory = runDirectory();
        Room room = liveRoom("pending-restart");
        message(room, "PENDING 복구 질문?", START.plusSeconds(1));
        long id = insertPending(room);
        try (FakeGemini server = new FakeGemini(0)) {
            Process child = start(directory.resolve("pending-restart.log"), server);
            await(() -> "COMPLETED".equals(analysisStatusOrNull(room)), "PENDING 자동 재개");
            child.destroy();
            assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(analysisId(room)).isEqualTo(id);
            assertThat(server.calls()).isEqualTo(1);
        }
    }

    @Test
    void Finalization_SIGTERM은_새_window를_막고_재시작에서_lease를_재획득한다() throws Exception {
        Path directory = runDirectory();
        Room room = endedRoom("finalization-term");
        message(room, "마지막 구간 질문?", START.plusSeconds(1));
        try (FakeGemini server = new FakeGemini(1)) {
            Process first = start(directory.resolve("finalization-term.log"), server);
            await(server.entered, "Finalization Gemini 요청");
            first.destroy();
            server.release();
            assertThat(first.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(requireAnalysisStatus(room, "종료 중 완료된 분석")).isEqualTo("COMPLETED");
            assertThat(requireFinalizationStatus(room, "종료 중 해제된 finalization lease")).isEqualTo("PENDING");

            Process second = start(directory.resolve("finalization-restart.log"), server);
            await(() -> "COMPLETED".equals(finalizationStatusOrNull(room)), "Finalization lease 재획득 후 완료");
            second.destroy();
            assertThat(second.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(server.calls()).as("완료 analysis는 Finalization 재개 시 재호출하지 않음").isEqualTo(1);
        }
    }

    private Process start(Path log, FakeGemini server) throws Exception {
        Path directory = log.toAbsolutePath().getParent();
        Path jar = classpathJar(directory);
        String java = ProcessHandle.current().info().command().orElseThrow();
        ProcessBuilder builder = new ProcessBuilder(java, "-Xmx256m", "-XX:ActiveProcessorCount=2", "-cp",
                jar.toString(), AiShutdownTestProcess.class.getName());
        var env = builder.environment();
        env.clear();
        copySystem(env, "SystemRoot"); copySystem(env, "TMPDIR"); copySystem(env, "TMP"); copySystem(env, "TEMP");
        env.put("AI_SHUTDOWN_JDBC_URL", URL); env.put("AI_SHUTDOWN_JDBC_USERNAME", USER);
        env.put("AI_SHUTDOWN_JDBC_PASSWORD", PASSWORD);
        env.put("AI_SHUTDOWN_GEMINI_BASE_URL", server.origin());
        env.put("GEMINI_API_KEY", "shutdown-test-key"); env.put("GEMINI_MODEL", "shutdown-test-model");
        env.put("PARTICIPANT_JOIN_SECRET", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        copyEnvironment(env, "AI_SHUTDOWN_REDIS_HOST");
        copyEnvironment(env, "AI_SHUTDOWN_REDIS_PORT");
        builder.directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        Process child = builder.start();
        children.add(child);
        return child;
    }

    private static Path runDirectory() throws IOException {
        Path directory = Path.of("build", "shutdown-verify", UUID.randomUUID().toString());
        return Files.createDirectories(directory);
    }

    private static void copySystem(java.util.Map<String, String> target, String key) {
        if (System.getenv(key) != null) target.put(key, System.getenv(key));
    }
    private static void copyEnvironment(java.util.Map<String, String> target, String key) {
        if (System.getenv(key) != null) target.put(key, System.getenv(key));
    }

    private static Path classpathJar(Path directory) throws IOException {
        var entries = new LinkedHashSet<String>();
        for (var loader = AiShutdownRecoveryProcessIntegrationTest.class.getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) for (var url : urls.getURLs()) entries.add(URI.create(url.toExternalForm()).toASCIIString());
        }
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) entries.add(Path.of(entry).toUri().toASCIIString());
        var manifest = new Manifest(); manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, String.join(" ", entries));
        Path jar = Files.createTempFile(directory, "ai-shutdown-classpath-", ".jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) { }
        return jar;
    }

    private Room liveRoom(String tag) throws Exception { return room(tag, "LIVE", null); }
    private Room endedRoom(String tag) throws Exception { return room(tag, "ENDED", START.plusSeconds(30)); }
    private Room room(String tag, String status, LocalDateTime endedAt) throws Exception {
        String key = tag + "-" + UUID.randomUUID();
        update("INSERT INTO users(email,password_hash,name,created_at) VALUES (?, 'hash', 'host', NOW())", key + "@test.invalid");
        long host = single("SELECT id FROM users WHERE email=?", key + "@test.invalid");
        update("INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at,started_at,ended_at) VALUES (?,?,?, ?,NOW(),?,?)",
                host, "shutdown verify", key, status, START, endedAt);
        long room = single("SELECT id FROM lecture_rooms WHERE join_code=?", key);
        update("INSERT INTO lecture_participants(lecture_room_id,nickname,participant_token_hash,joined_at) VALUES (?, 'audience', ?, NOW())", room, key + "-participant");
        return new Room(room, single("SELECT id FROM lecture_participants WHERE participant_token_hash=?", key + "-participant"));
    }
    private void message(Room room, String content, LocalDateTime at) throws Exception { update("INSERT INTO chat_messages(lecture_room_id,participant_id,content,received_at) VALUES (?,?,?,?)", room.id, room.participant, content, at); }
    private long insertPending(Room room) throws Exception { update("INSERT INTO ai_analyses(lecture_room_id,window_start_at,window_end_at,status,created_at) VALUES (?,?,?,'PENDING',NOW())", room.id, START, START.plusSeconds(30)); return analysisId(room); }
    private String analysisStatusOrNull(Room room) {
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD);
             var s = c.prepareStatement("SELECT status FROM ai_analyses WHERE lecture_room_id=? AND window_start_at=?")) {
            bind(s, room.id, START);
            try (var result = s.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    private String requireAnalysisStatus(Room room, String phase) {
        String status = analysisStatusOrNull(room);
        if (status == null) {
            throw new AssertionError(phase + ": 분석 행이 없습니다. roomId=" + room.id + ", windowStart=" + START);
        }
        return status;
    }
    private long analysisId(Room room) throws Exception { return single("SELECT id FROM ai_analyses WHERE lecture_room_id=? AND window_start_at=?", room.id, START); }
    private long analysisCount(Room room) { return count("SELECT COUNT(*) FROM ai_analyses WHERE lecture_room_id=? AND window_start_at=?", room.id, START); }
    private long completedBatchCount(Room room) { return count("SELECT COUNT(*) FROM ai_analysis_batches b JOIN ai_analyses a ON a.id=b.analysis_id WHERE a.lecture_room_id=? AND b.status='COMPLETED'", room.id); }
    private List<String> batchStatuses(Room room) { return strings("SELECT b.status FROM ai_analysis_batches b JOIN ai_analyses a ON a.id=b.analysis_id WHERE a.lecture_room_id=? ORDER BY b.batch_index", room.id); }
    private long topicMessageLinks(Room room) { return count("SELECT COUNT(*) FROM ai_topic_group_messages m JOIN ai_topic_groups g ON g.id=m.topic_group_id JOIN ai_analyses a ON a.id=g.analysis_id WHERE a.lecture_room_id=?", room.id); }
    private long distinctTopicMessageLinks(Room room) { return count("SELECT COUNT(DISTINCT m.chat_message_id) FROM ai_topic_group_messages m JOIN ai_topic_groups g ON g.id=m.topic_group_id JOIN ai_analyses a ON a.id=g.analysis_id WHERE a.lecture_room_id=?", room.id); }
    private long topicGroupCount(Room room) { return count("SELECT COUNT(*) FROM ai_topic_groups g JOIN ai_analyses a ON a.id=g.analysis_id WHERE a.lecture_room_id=?", room.id); }
    private long llmUsageCount(Room room) { return count("SELECT COUNT(*) FROM ai_llm_call_usages u JOIN ai_analyses a ON a.id=u.analysis_id WHERE a.lecture_room_id=?", room.id); }
    private String finalizationStatusOrNull(Room room) {
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD);
             var s = c.prepareStatement("SELECT status FROM ai_analysis_finalizations WHERE lecture_room_id=?")) {
            bind(s, room.id);
            try (var result = s.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    private String requireFinalizationStatus(Room room, String phase) {
        String status = finalizationStatusOrNull(room);
        if (status == null) {
            throw new AssertionError(phase + ": finalization 행이 없습니다. roomId=" + room.id);
        }
        return status;
    }
    private long count(String sql, Object... args) { return single(sql, args); }
    private long single(String sql, Object... args) { try (var c=DriverManager.getConnection(URL,USER,PASSWORD); var s=c.prepareStatement(sql)) { bind(s,args); try(var r=s.executeQuery()){r.next(); return r.getLong(1);}} catch(Exception e){throw new RuntimeException(e);} }
    private List<String> strings(String sql, Object... args) { try (var c=DriverManager.getConnection(URL,USER,PASSWORD); var s=c.prepareStatement(sql)) { bind(s,args);try(var r=s.executeQuery()){List<String> out=new ArrayList<>();while(r.next())out.add(r.getString(1));return out;}} catch(Exception e){throw new RuntimeException(e);} }
    private void update(String sql,Object... args)throws Exception{try(var c=DriverManager.getConnection(URL,USER,PASSWORD);var s=c.prepareStatement(sql)){bind(s,args);s.executeUpdate();}}
    private static void bind(java.sql.PreparedStatement s,Object... args)throws Exception{for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);}
    private static void await(CountDownLatch latch,String name)throws Exception{assertThat(latch.await(30,TimeUnit.SECONDS)).as(name).isTrue();}
    private static void await(Checked condition,String name)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);while(System.nanoTime()<end){if(condition.ok())return;Thread.sleep(50);}throw new AssertionError("시간 초과: "+name);}
    private static String log(Path path)throws IOException{return Files.exists(path)?Files.readString(path):"";}
    private static String required(String key){String value=System.getenv(key);if(value==null||value.isBlank())throw new IllegalStateException(key+" is required for opt-in shutdown test");return value;}
    private record Room(long id,long participant){}
    @FunctionalInterface private interface Checked { boolean ok() throws Exception; }

    private static final class FakeGemini implements AutoCloseable {
        private final HttpServer server; private final AtomicInteger calls=new AtomicInteger();
        private final AtomicInteger firstBatchCalls=new AtomicInteger(); private final CountDownLatch entered;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private volatile CountDownLatch release=new CountDownLatch(1); private volatile int blockFrom=Integer.MAX_VALUE;
        FakeGemini(int blockCount)throws IOException{entered=new CountDownLatch(blockCount);server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);server.createContext("/v1beta/models/shutdown-test-model:generateContent",this::handle);server.start();}
        String origin(){return "http://127.0.0.1:"+server.getAddress().getPort()+"/v1beta";} int calls(){return calls.get();} int firstBatchCalls(){return firstBatchCalls.get();}
        void blockFromCall(int call){blockFrom=call;} void release(){release.countDown();}
        private void handle(HttpExchange exchange)throws IOException{try{int call=calls.incrementAndGet();JsonNode body=JSON.readTree(exchange.getRequestBody());String payload=body.path("contents").path(0).path("parts").path(0).path("text").asText();JsonNode messages=JSON.readTree(payload).path("messages");if(messages.size()==100)firstBatchCalls.incrementAndGet();if(call>=blockFrom||entered.getCount()>0){entered.countDown();try{release.await(30,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}StringBuilder ids=new StringBuilder();for(JsonNode message:messages){if(!ids.isEmpty())ids.append(',');ids.append(message.path("messageId").asLong());}String json="{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"{\\\"topics\\\":[{\\\"topic\\\":\\\"질문\\\",\\\"summary\\\":\\\"질문 요약\\\",\\\"category\\\":\\\"QUESTION\\\",\\\"sourceMessageIds\\\":["+ids+"]}]}\"}]}}],\"usageMetadata\":{\"promptTokenCount\":1,\"candidatesTokenCount\":1,\"totalTokenCount\":2}}";byte[] bytes=json.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}catch(Exception ignored){ }finally{exchange.close();}}
        @Override public void close() {
            release();
            server.stop(0);
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Fake Gemini executor가 제한 시간 내 종료되지 않았습니다.");
                    }
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Fake Gemini executor 종료 대기가 인터럽트되었습니다.", e);
            }
        }
    }
}
