package com.react.report.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.ReActApplication;
import com.react.report.service.BackgroundReportClient;
import com.react.report.service.OpenAiReportOverviewClient;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** Runs the normal room-end workflow against isolated local services and a timed Responses API stub. */
@TestConfiguration(proxyBeanMethods = false)
@Profile("report-load")
public class ReportLoadServer {
    public static void main(String[] args) throws IOException {
        var readyFile = System.getenv("REPORT_LOAD_READY_FILE");
        var monitorReadyFile = System.getenv("REPORT_LOAD_MONITOR_READY_FILE");
        var mysqlPort = port("REPORT_LOAD_MYSQL_PORT", 18643);
        var redisPort = port("REPORT_LOAD_REDIS_PORT", 18644);
        boolean background = Boolean.parseBoolean(System.getenv("REPORT_LOAD_BACKGROUND"));
        String webhookSecret = background ? System.getenv("REPORT_LOAD_WEBHOOK_SECRET") : "";
        var launcher = new SpringApplicationBuilder(ReActApplication.class, ReportLoadServer.class);
        if (Boolean.parseBoolean(System.getenv("REPORT_LOAD_STT_REQUEST_TIMING"))) {
            launcher.sources(SttRequestTiming.class);
        }
        if (Boolean.parseBoolean(System.getenv("REPORT_LOAD_STT_POOL_TIMING"))) {
            launcher.properties("spring.jpa.properties.hibernate.session.events.auto=com.react.report.config.SttPoolTimingListener");
        }
        var settings = new ArrayList<>(List.of(
                "--spring.config.location=classpath:/application.yml", "--spring.profiles.active=report-load",
                "--server.address=127.0.0.1", "--server.port=" + (readyFile == null ? 18640 : 0),
                "--server.servlet.session.cookie.secure=false",
                "--management.metrics.distribution.slo.hikaricp.connections.acquire=100us,500us,1ms,5ms,10ms,50ms,100ms,500ms,1s,5s,30s",
                "--spring.datasource.url=jdbc:mysql://127.0.0.1:" + mysqlPort + "/report_load?serverTimezone=Asia/Seoul&allowPublicKeyRetrieval=true&useSSL=false",
                "--spring.datasource.username=root", "--spring.datasource.password=local-only-report",
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + redisPort,
                "--PARTICIPANT_JOIN_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "--app.ai.report.api-key=", "--app.ai.report.background-enabled=" + background,
                "--app.ai.report.alert.webhook-url=", "--app.ai.report.webhook-secret=" + webhookSecret,
                "--app.ai.audience.gemini.api-key=", "--app.ai.audience.gemini.base-url=" + mockOrigin()));
        if (monitorReadyFile != null) {
            settings.add("--management.server.address=127.0.0.1");
            settings.add("--management.server.port=0");
        }
        var context = launcher.run(settings.toArray(String[]::new));
        if (readyFile != null) {
            try {
                int boundPort = ((WebServerApplicationContext) context).getWebServer().getPort();
                if (monitorReadyFile != null) {
                    int monitorPort = context.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                    if (monitorPort <= 0 || monitorPort == boundPort) {
                        throw new IllegalStateException("Management listener must have its own bound port");
                    }
                    publishPort(Path.of(monitorReadyFile), monitorPort);
                }
                publishPort(Path.of(readyFile), boundPort);
            } catch (IOException | RuntimeException e) {
                context.close();
                throw e;
            }
        }
    }

    private static int port(String variable, int fallback) {
        String value = System.getenv(variable);
        int port = value == null ? fallback : Integer.parseInt(value);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port for " + variable);
        return port;
    }

    private static URI mockOrigin() {
        return URI.create("http://127.0.0.1:" + port("REPORT_LOAD_MOCK_PORT", 18641));
    }

    private static void publishPort(Path readyFile, int port) throws IOException {
        Path temp = Files.createTempFile(readyFile.toAbsolutePath().getParent(), "server-port-", ".tmp");
        try {
            Files.writeString(temp, Integer.toString(port), StandardCharsets.US_ASCII);
            Files.move(temp, readyFile, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Bean
    @Primary
    OpenAiReportOverviewClient localReportClient(ObjectMapper mapper) throws IOException {
        var transport = ReportOverviewConfiguration.transport();
        URI mock = mockOrigin();
        var http = RestClient.builder().requestFactory((uri, method) ->
                transport.createRequest(mock.resolve(uri.getPath()), method)).build();
        var prompt = new ClassPathResource("report/report-system-prompt.txt").getContentAsString(StandardCharsets.UTF_8);
        try (var schema = new ClassPathResource("report/report-draft.schema.json").getInputStream()) {
            return new OpenAiReportOverviewClient(http, mapper, "fixture-key", "fixture-model", prompt, mapper.readTree(schema));
        }
    }

    @Bean
    @Primary
    BackgroundReportClient localBackgroundReportClient(OpenAiReportOverviewClient localReportClient) {
        return localReportClient.background();
    }
}
