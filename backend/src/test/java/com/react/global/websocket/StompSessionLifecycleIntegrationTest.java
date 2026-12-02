package com.react.global.websocket;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SCRUM-164 실제 WebSocket 연결 수명과 CSRF 인증을 검증한다.
 *
 * HTTP 로그인·로그아웃과 STOMP 연결을 함께 사용한다.
 * 단순 메서드 호출이 아니라 실제 서버를 통해
 * HTTP 세션의 변경이 WebSocket에 반영되는지 확인한다.
 */
class StompSessionLifecycleIntegrationTest
        extends StompIntegrationTestSupport {

    @Test
    void 탈퇴하면_다른_기기와_방의_청중_연결이_끊기고_재가입해도_이전_세션은_접근할_수_없다() throws Exception {
        String email = "withdraw-" + UUID.randomUUID() + "@example.com";
        var owner = newHost(email);
        var room = newRoom(owner, "준비 중 강연");
        var joined = participants.join(room.getJoinCode(), "대기자", UUID.randomUUID().toString(), Map.of(), CURRENT_VERSION);
        String first = loginCookies(email);
        String second = loginCookies(email);
        StompSession host = client.connect(StompTestClient.ALLOWED_ORIGIN, second);
        String cookie = "PARTICIPANT_SESSION_" + room.getId() + "=" + joined.rawToken();
        StompSession audience = client.connect(StompTestClient.ALLOWED_ORIGIN, cookie);
        try {
            String topic = "/topic/rooms/" + room.getId() + "/status";
            var received = client.subscribe(audience, topic);
            assertThat(StompTestClient.awaitBroadcast(received,
                    () -> broker.convertAndSend(topic, Map.of("type", "TEST_SUBSCRIBED")))).isNotNull();
            String path = "/api/v1/auth/me/withdrawal";
            String confirmation = json.readTree(getWithCookie(first, path).body()).path("data").path("confirmationToken").asText();
            String request = json.writeValueAsString(Map.of("password", PASSWORD, "confirmationToken", confirmation));
            assertThat(postWithCsrf(first, path, request).statusCode()).isEqualTo(202);
            assertThat(StompTestClient.awaitClosed(host)).isTrue();
            assertThat(StompTestClient.awaitClosed(audience)).isTrue();

            var replacement = newHost(email);
            assertThat(replacement.getId()).isNotEqualTo(owner.getId());
            assertThat(getWithCookie(first, "/api/v1/auth/me").statusCode()).isEqualTo(401);
            assertThat(getWithCookie(second, "/api/v1/auth/me").statusCode()).isEqualTo(401);
            var me = getWithCookie(loginCookies(email), "/api/v1/auth/me");
            assertThat(me.statusCode()).isEqualTo(200);
            assertThat(json.readTree(me.body()).path("data").path("userId").asLong()).isEqualTo(replacement.getId());
        } finally {
            if (host.isConnected()) host.disconnect();
            if (audience.isConnected()) audience.disconnect();
        }
    }

    private HttpResponse<String> getWithCookie(String cookies, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.COOKIE, cookies).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void HOST가_로그아웃하면_기존_WebSocket이_종료된다()
            throws Exception {

        String email = createHost();

        // 실제 HTTP 로그인을 통해 세션 쿠키 발급
        String cookies = loginCookies(email);

        // 발급받은 세션으로 WebSocket 연결
        StompSession session = client.connect(
                StompTestClient.ALLOWED_ORIGIN,
                cookies
        );

        try {
            assertThat(session.isConnected()).isTrue();

            // 실제 로그아웃 API 호출
            HttpResponse<String> response = postWithCsrf(
                    cookies,
                    "/api/v1/auth/logout",
                    null
            );

            assertThat(response.statusCode()).isEqualTo(204);

            // HTTP 세션이 무효화되면
            // 이미 연결된 WebSocket도 종료되어야 한다.
            assertThat(
                    StompTestClient.awaitClosed(session)
            ).isTrue();

        } finally {
            if (session.isConnected()) {
                session.disconnect();
            }
        }
    }

    @Test
    void HOST가_로그아웃하면_같은_HTTP_세션의_모든_WebSocket만_종료된다()
            throws Exception {

        String email =
                "host-" + UUID.randomUUID() + "@example.com";

        var host = newHost(email);
        var room = newRoom(host, "다중 연결 종료 테스트");

        // 같은 계정으로 로그인하되 서로 다른 HTTP 세션을 발급받는다.
        String cookies = loginCookies(email);
        String otherCookies = loginCookies(email);

        assertThat(cookies).isNotEqualTo(otherCookies);

        var sessions = new ArrayList<StompSession>();

        try {
            // 동일한 HTTP 세션에서 여러 WebSocket을 연결한다.
            for (int i = 0; i < 3; i++) {
                StompSession session = client.connectWithRole(
                        StompTestClient.ALLOWED_ORIGIN,
                        "HOST",
                        cookies
                );

                sessions.add(session);

                assertThat(session.isConnected()).isTrue();
            }

            // 동일 계정의 별도 HTTP 세션으로 WebSocket을 연결한다.
            StompSession otherSession = client.connectWithRole(
                    StompTestClient.ALLOWED_ORIGIN,
                    "HOST",
                    otherCookies
            );

            sessions.add(otherSession);

            assertThat(otherSession.isConnected()).isTrue();

            // 첫 번째 HTTP 세션만 로그아웃한다.
            HttpResponse<String> response = postWithCsrf(
                    cookies,
                    "/api/v1/auth/logout",
                    null
            );

            assertThat(response.statusCode()).isEqualTo(204);

            // 로그아웃한 HTTP 세션의 모든 WebSocket이 종료되어야 한다.
            for (int i = 0; i < 3; i++) {
                assertThat(
                        StompTestClient.awaitClosed(sessions.get(i))
                ).isTrue();
            }

            // 무효화된 HTTP 세션으로 HOST 연결을 다시 생성할 수 없어야 한다.
            assertThatThrownBy(() ->
                    client.connectWithRole(
                            StompTestClient.ALLOWED_ORIGIN,
                            "HOST",
                            cookies
                    )
            ).isInstanceOf(ExecutionException.class);

            // 같은 계정이라도 별도의 HTTP 세션은 유지되어야 한다.
            assertThat(otherSession.isConnected()).isTrue();

            String destination =
                    "/topic/rooms/" + room.getId() + "/chat";

            var received = client.subscribe(
                    otherSession,
                    destination
            );

            // 별도 HTTP 세션은 실제로 구독하고 방송도 받을 수 있어야 한다.
            assertThat(
                    StompTestClient.awaitBroadcast(
                            received,
                            () -> broker.convertAndSend(
                                    destination,
                                    Map.of("type", "WARMUP")
                            )
                    )
            ).containsEntry("type", "WARMUP");

        } finally {
            for (StompSession session : sessions) {
                if (session.isConnected()) {
                    session.disconnect();
                }
            }
        }
    }

    @Test
    void HOST가_다른_계정으로_재로그인하면_기존_WebSocket이_종료된다()
            throws Exception {

        String firstEmail = createHost();
        String secondEmail = createHost();

        // 첫 번째 강연자로 로그인
        String cookies = loginCookies(firstEmail);

        StompSession session = client.connect(
                StompTestClient.ALLOWED_ORIGIN,
                cookies
        );

        try {
            assertThat(session.isConnected()).isTrue();

            // 동일 HTTP 세션에서 다른 계정으로 다시 로그인
            String requestBody = json.writeValueAsString(
                    Map.of(
                            "email", secondEmail,
                            "password", PASSWORD
                    )
            );

            HttpResponse<String> response = postWithCsrf(
                    cookies,
                    "/api/v1/auth/login",
                    requestBody
            );

            assertThat(response.statusCode()).isEqualTo(200);

            // 이전 계정에서 만든 WebSocket은
            // 새로운 로그인 이후 유지되면 안 된다.
            assertThat(
                    StompTestClient.awaitClosed(session)
            ).isTrue();

        } finally {
            if (session.isConnected()) {
                session.disconnect();
            }
        }
    }

    @Test
    void STOMP_CONNECT에_CSRF_토큰이_없으면_거절된다()
            throws Exception {

        String email = createHost();
        String cookies = loginCookies(email);

        // 정상 로그인 쿠키는 전달하지만
        // STOMP CONNECT에는 CSRF 헤더를 넣지 않는다.
        assertThatThrownBy(() ->
                connectWithCsrf(cookies, null)
        ).isInstanceOf(ExecutionException.class);
    }

    @Test
    void STOMP_CONNECT에_위조된_CSRF_토큰이_있으면_거절된다()
            throws Exception {

        String email = createHost();
        String cookies = loginCookies(email);

        // HTTP 세션은 정상이어도
        // 잘못된 CSRF 토큰으로는 CONNECT할 수 없다.
        assertThatThrownBy(() ->
                connectWithCsrf(
                        cookies,
                        "invalid-csrf-token"
                )
        ).isInstanceOf(ExecutionException.class);
    }

    /**
     * 테스트마다 새로운 HOST를 만든다.
     * 이메일 중복으로 인한 테스트 간 간섭을 방지한다.
     */
    private String createHost() {
        String email =
                "host-" + UUID.randomUUID() + "@example.com";

        newHost(email);

        return email;
    }

    /**
     * 실제 HTTP API를 호출한다.
     *
     * 기존 로그인 세션 쿠키로 CSRF 토큰을 조회한 뒤
     * 같은 세션으로 POST 요청을 전송한다.
     */
    private HttpResponse<String> postWithCsrf(
            String cookies,
            String path,
            String requestBody
    ) throws Exception {

        HttpClient http = HttpClient.newHttpClient();

        String baseUrl =
                "http://localhost:" + port;

        // 1. 기존 세션의 CSRF 토큰 조회
        HttpRequest csrfRequest = HttpRequest.newBuilder(
                        URI.create(
                                baseUrl + "/api/v1/auth/csrf"
                        )
                )
                .header(HttpHeaders.COOKIE, cookies)
                .GET()
                .build();

        HttpResponse<String> csrfResponse = http.send(
                csrfRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertThat(csrfResponse.statusCode())
                .isEqualTo(200);

        String csrfToken = json.readTree(
                        csrfResponse.body()
                )
                .path("data")
                .path("token")
                .asText();

        assertThat(csrfToken).isNotBlank();

        // 2. 기존 세션 쿠키와 CSRF 헤더로 POST 요청
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(baseUrl + path)
                )
                .header(HttpHeaders.COOKIE, cookies)
                .header("X-CSRF-TOKEN", csrfToken);

        if (requestBody == null) {
            request.POST(
                    HttpRequest.BodyPublishers.noBody()
            );
        } else {
            request.header(
                    HttpHeaders.CONTENT_TYPE,
                    "application/json"
            );

            request.POST(
                    HttpRequest.BodyPublishers.ofString(
                            requestBody
                    )
            );
        }

        return http.send(
                request.build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    /**
     * STOMP CONNECT의 CSRF 헤더를 직접 지정한다.
     *
     * 기존 StompTestClient는 정상 CSRF 토큰을
     * 자동으로 넣기 때문에, 누락·위조 상황은
     * 별도의 클라이언트를 사용해서 검증한다.
     */
    private StompSession connectWithCsrf(
            String cookies,
            String csrfToken
    ) throws Exception {

        WebSocketStompClient stompClient =
                new WebSocketStompClient(
                        new StandardWebSocketClient()
                );

        // WebSocket 핸드셰이크에는 정상 쿠키 전달
        WebSocketHttpHeaders handshakeHeaders =
                new WebSocketHttpHeaders();

        handshakeHeaders.setOrigin(
                StompTestClient.ALLOWED_ORIGIN
        );

        handshakeHeaders.add(
                HttpHeaders.COOKIE,
                cookies
        );

        // STOMP CONNECT 헤더에는
        // 테스트에서 지정한 CSRF 토큰만 전달
        StompHeaders connectHeaders = new StompHeaders();

        if (csrfToken != null) {
            connectHeaders.add(
                    "X-CSRF-TOKEN",
                    csrfToken
            );
        }

        String url =
                "ws://localhost:" + port + "/ws";

        return stompClient.connectAsync(
                        url,
                        handshakeHeaders,
                        connectHeaders,
                        new StompSessionHandlerAdapter() {
                        }
                )
                .get(5, TimeUnit.SECONDS);
    }
}
