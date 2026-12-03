package com.react.report.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.report.service.BackgroundReportClient;
import com.react.report.service.OpenAiReportOverviewClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReportOverviewTransportTest {
    @ParameterizedTest
    @ValueSource(ints = {200, 404})
    @Timeout(10)
    void 삭제_요청은_JSON으로_표시하고_빈_본문의_길이를_명시한다(int status) throws Exception {
        record Received(String method, String contentType, String contentLength, String transferEncoding, int bodyLength) {}
        var received = new AtomicReference<Received>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses/resp_fixture", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                received.set(new Received(exchange.getRequestMethod(), headers.getFirst("Content-Type"),
                        headers.getFirst("Content-Length"), headers.getFirst("Transfer-Encoding"),
                        exchange.getRequestBody().readAllBytes().length));
                if (status == 404) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                var confirmation = "{\"id\":\"resp_fixture\",\"deleted\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, confirmation.length);
                exchange.getResponseBody().write(confirmation);
            }
        });
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var transport = ReportOverviewConfiguration.transport();
            var http = RestClient.builder().requestFactory((uri, method) ->
                    transport.createRequest(origin.resolve(uri.getPath()), method)).build();
            var mapper = new ObjectMapper();
            var client = new OpenAiReportOverviewClient(http, mapper, "fixture-key", "fixture-model", "",
                    mapper.createObjectNode());

            if (status == 404) {
                assertThatThrownBy(() -> client.background().delete("resp_fixture"))
                        .isInstanceOf(BackgroundReportClient.NotFound.class);
            } else {
                client.background().delete("resp_fixture");
            }

            assertThat(received.get()).isEqualTo(new Received("DELETE", "application/json", "0", null, 0));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(10)
    void 서버가_본문을_읽고_응답_전에_끊겨도_같은_POST를_재전송하지_않는다() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/responses", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
            }
        });
        server.start();
        try {
            var client = RestClient.builder().requestFactory(ReportOverviewConfiguration.transport()).build();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/responses";
            assertThatThrownBy(() -> client.post().uri(url).body(Map.of("background", true))
                    .retrieve().toBodilessEntity()).isInstanceOf(RestClientException.class);
            assertThat(requests).hasValue(1);
        } finally {
            server.stop(0);
        }
    }
}
