package com.react.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.User;
import com.react.auth.service.SocialProviderClient;
import com.react.auth.service.SocialProviderClient.Profile;
import com.react.auth.service.SocialProviderClient.Provider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.servlet.session.cookie.secure=false", "app.auth.mail-from="})
@ActiveProfiles("test")
class SocialLoginHttpIntegrationTest {
    @LocalServerPort int port;
    @Autowired DataSource source;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean SocialProviderClient providers;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void prepareDatabase() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(source).load().migrate();
    }

    @ParameterizedTest
    @EnumSource(Provider.class)
    void acceptsOnlyNameTermsAndPendingTokenThenSignsInByProviderSubject(Provider provider) throws Exception {
        String subject = UUID.randomUUID().toString();
        String email = subject + "@example.test";
        when(providers.configured(provider)).thenReturn(true);
        when(providers.authorization(eq(provider), anyString(), anyString())).thenAnswer(call ->
                URI.create("https://provider.example.test/authorize?state=" + call.getArgument(1, String.class)));
        when(providers.exchange(eq(provider), eq("test-code"), anyString(), anyString())).thenReturn(
                new Profile(provider, subject, "강연자", email), new Profile(provider, subject, "변경된 이름", ""));

        try {
            assertThat(callback(provider)).isEqualTo("/social-signup");
            String firstAnonymousSession = sessionCookie();
            JsonNode pending = data(get("/social/pending"));
            assertThat(pending.path("email").asText()).isEqualTo(email);
            var form = Map.of("name", "강연자", "termsVersion", User.TERMS_VERSION,
                    "privacyVersion", User.PRIVACY_VERSION, "pendingToken", pending.path("pendingToken").asText());
            assertThat(data(post("/social/complete", form)).path("returnTo").asText()).isEqualTo("/host/rooms/history");
            assertThat(sessionCookie()).isNotEqualTo(firstAnonymousSession);
            JsonNode firstUser = data(get("/me"));
            assertThat(firstUser.path("email").asText()).isEqualTo(email);
            assertThat(post("/logout", Map.of()).statusCode()).isEqualTo(204);

            assertThat(get("/me").statusCode()).isEqualTo(401);
            assertThat(callback(provider)).isEqualTo("/host/rooms/history");
            JsonNode returningUser = data(get("/me"));
            assertThat(returningUser.path("userId").asLong()).isPositive().isEqualTo(firstUser.path("userId").asLong());
            assertThat(returningUser.path("email").asText()).isEqualTo(email);
            assertThat(post("/logout", Map.of()).statusCode()).isEqualTo(204);
        } finally {
            jdbc.sql("DELETE FROM users WHERE email=?").param(email).update();
            browser.close();
        }
    }

    private String callback(Provider provider) throws Exception {
        String path = "/social/" + provider.key();
        var start = get(path + "/start?returnTo=%2Fhost%2Frooms%2Fhistory");
        assertThat(start.statusCode()).isEqualTo(302);
        URI authorization = URI.create(start.headers().firstValue("Location").orElseThrow());
        var response = get(path + "/callback?" + authorization.getQuery() + "&code=test-code");
        assertThat(response.statusCode()).isEqualTo(302);
        return URI.create(response.headers().firstValue("Location").orElseThrow()).getPath();
    }

    private String sessionCookie() {
        return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("HOST_SESSION"))
                .findFirst().map(HttpCookie::getValue).orElseThrow();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth" + path))
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return browser.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
        JsonNode csrf = data(get("/csrf"));
        return browser.send(request(path).header(csrf.path("headerName").asText(), csrf.path("token").asText())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(form))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode data(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).path("data");
    }
}
