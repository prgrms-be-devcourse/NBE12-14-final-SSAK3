package com.react.auth.service;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

@Component
public class SocialProviderClient {
    public enum Provider {
        GOOGLE("https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token",
                "https://openidconnect.googleapis.com/v1/userinfo"),
        NAVER("https://nid.naver.com/oauth2.0/authorize", "https://nid.naver.com/oauth2.0/token",
                "https://openapi.naver.com/v1/nid/me");

        private final String authorization;
        private final String token;
        private final String userInfo;

        Provider(String authorization, String token, String userInfo) {
            this.authorization = authorization;
            this.token = token;
            this.userInfo = userInfo;
        }

        public String key() { return name().toLowerCase(Locale.ROOT); }

        public static Optional<Provider> fromKey(String key) {
            return Arrays.stream(values()).filter(provider -> provider.key().equals(key)).findFirst();
        }
    }

    public record Profile(Provider provider, String subject, String name, String email) {
        public Profile {
            email = contactEmail(email);
        }
    }

    private final Environment environment;
    private final String publicUrl;
    private final RestClient http;

    @Autowired
    public SocialProviderClient(Environment environment, @Value("${app.auth.public-url:http://localhost:5173}") String publicUrl) {
        this(environment, publicUrl, providerHttpClient());
    }

    SocialProviderClient(Environment environment, String publicUrl, RestClient http) {
        this.environment = environment;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
        this.http = http;
    }

    private static RestClient providerHttpClient() {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(8));
        return RestClient.builder().requestFactory(factory).build();
    }

    public boolean configured(Provider provider) {
        return !setting(provider, "CLIENT_ID").isBlank() && !setting(provider, "CLIENT_SECRET").isBlank();
    }

    public URI authorization(Provider provider, String state, String verifier) {
        return authorizationRequest(provider, state, verifier).build().encode().toUri();
    }

    public URI withdrawalAuthorization(Provider provider, String state, String verifier) {
        var uri = authorizationRequest(provider, state, verifier);
        switch (provider) {
            case NAVER -> uri.queryParam("auth_type", "reauthenticate");
            case GOOGLE -> uri.queryParam("prompt", "select_account");
        }
        return uri.build().encode().toUri();
    }

    private UriComponentsBuilder authorizationRequest(Provider provider, String state, String verifier) {
        var uri = UriComponentsBuilder.fromUriString(provider.authorization)
                .queryParam("response_type", "code").queryParam("client_id", setting(provider, "CLIENT_ID"))
                .queryParam("redirect_uri", callback(provider)).queryParam("state", state);
        if (provider == Provider.GOOGLE) {
            uri.queryParam("scope", "openid email profile");
            uri.queryParam("code_challenge", challenge(verifier)).queryParam("code_challenge_method", "S256");
        }
        return uri;
    }

    public Profile exchange(Provider provider, String code, String state, String verifier) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", setting(provider, "CLIENT_ID"));
        form.add("client_secret", setting(provider, "CLIENT_SECRET"));
        form.add("code", code);
        form.add("redirect_uri", callback(provider));
        if (provider == Provider.NAVER) form.add("state", state);
        else form.add("code_verifier", verifier);

        JsonNode token = http.post().uri(provider.token)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).accept(MediaType.APPLICATION_JSON)
                .body(form).retrieve().body(JsonNode.class);
        if (token == null || token.path("access_token").asText("").isBlank()) throw invalidResponse();

        JsonNode profile = http.get().uri(provider.userInfo)
                .headers(headers -> headers.setBearerAuth(token.get("access_token").asText()))
                .accept(MediaType.APPLICATION_JSON).retrieve().body(JsonNode.class);
        return readProfile(provider, profile);
    }

    static Profile readProfile(Provider provider, JsonNode data) {
        if (data == null) throw invalidResponse();
        JsonNode fields = switch (provider) {
            case GOOGLE -> data;
            case NAVER -> data.path("response");
        };
        JsonNode id = switch (provider) {
            case GOOGLE -> data.path("sub");
            case NAVER -> fields.path("id");
        };
        String subject = id.asText("");
        if ((!id.isTextual() && !id.isIntegralNumber()) || subject.isBlank() || subject.length() > 255) {
            throw invalidResponse();
        }
        String name = fields.path("name").asText(fields.path("nickname").asText(""));
        JsonNode verified = fields.path("email_verified");
        boolean acceptsContact = provider == Provider.NAVER || (verified.isBoolean() && verified.booleanValue());
        return new Profile(provider, subject, name, acceptsContact ? fields.path("email").textValue() : null);
    }

    // 연락처가 없거나 사용할 수 없어도 기존 회원은 제공자 식별자로 로그인한다.
    private static String contactEmail(String value) {
        if (value == null) return "";
        String email = AuthService.normalizeEmail(value);
        int at = email.indexOf('@');
        if (email.length() > 255 || at < 1 || at > 64 || email.indexOf('.', at) < at + 2
                || email.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) return "";
        try {
            var address = new InternetAddress(email, true);
            address.validate();
            return !address.isGroup() && email.equals(address.getAddress()) ? email : "";
        } catch (AddressException invalid) {
            return "";
        }
    }

    private static RestClientException invalidResponse() {
        return new RestClientException("소셜 로그인 응답을 확인할 수 없습니다.");
    }

    private String callback(Provider provider) {
        return publicUrl + "/api/v1/auth/social/" + provider.key() + "/callback";
    }

    private String setting(Provider provider, String key) {
        return environment.getProperty("OAUTH_" + provider.name() + "_" + key, "");
    }

    private static String challenge(String verifier) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
