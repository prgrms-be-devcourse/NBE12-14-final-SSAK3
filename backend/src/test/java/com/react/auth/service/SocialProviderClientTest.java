package com.react.auth.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import static com.react.auth.service.SocialProviderClient.Provider;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SocialProviderClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final MockEnvironment env = new MockEnvironment();
    private final RestClient.Builder http = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final SocialProviderClient client = new SocialProviderClient(env, "https://studio.example", http.build());

    @ParameterizedTest
    @EnumSource(Provider.class)
    void usesServerToServerTokenAndProfileEndpoints(Provider provider) {
        String verifier = "test-verifier-01234567890123456789012345678901234567890123456789";
        env.setProperty("OAUTH_" + provider.name() + "_CLIENT_ID", "test-client");
        env.setProperty("OAUTH_" + provider.name() + "_CLIENT_SECRET", "test-secret");
        assertThat(client.configured(provider)).isTrue();
        String start = client.authorization(provider, "test-state", verifier).toString();
        assertThat(start).contains("client_id=test-client", "state=test-state", "/social/" + provider.key() + "/callback")
                .doesNotContain("test-secret", verifier);
        boolean google = provider == Provider.GOOGLE;
        if (google) assertThat(start).contains("code_challenge_method=S256", "code_challenge=");
        assertThat(start).doesNotContain("auth_type=reauthenticate", "prompt=select_account");
        String recheck = client.withdrawalAuthorization(provider, "test-state", verifier).toString();
        assertThat(recheck).contains(google ? "prompt=select_account" : "auth_type=reauthenticate",
                "/social/" + provider.key() + "/callback", "state=test-state");
        if (google) assertThat(recheck).contains("code_challenge_method=S256", "code_challenge=");
        String tokenUrl = google ? "https://oauth2.googleapis.com/token" : "https://nid.naver.com/oauth2.0/token";
        String userInfo = google ? "https://openidconnect.googleapis.com/v1/userinfo" : "https://openapi.naver.com/v1/nid/me";
        server.expect(requestTo(tokenUrl)).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("client_secret=test-secret")))
                .andExpect(content().string(containsString(google ? "code_verifier=" + verifier : "state=test-state")))
                .andRespond(withSuccess("{\"access_token\":\"test-bearer\"}", MediaType.APPLICATION_JSON));
        String json = google ? "{\"sub\":\"app-user\"}" : "{\"resultcode\":\"00\",\"response\":{\"id\":\"app-user\"}}";
        server.expect(requestTo(userInfo)).andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-bearer"))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
        var profile = client.exchange(provider, "test-code", "test-state", verifier);
        assertThat(profile.subject()).isEqualTo("app-user");
        assertThat(profile.email()).isEmpty();
        server.verify();
    }

    @ParameterizedTest
    @EnumSource(Provider.class)
    void missingProviderIdentityCannotFallBackToEmail(Provider provider) throws Exception {
        var data = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                "{\"email\":\"same@example.com\",\"response\":{\"email\":\"same@example.com\"}}");
        assertThatThrownBy(() -> SocialProviderClient.readProfile(provider, data)).isInstanceOf(RestClientException.class);
    }

    @Test
    void onlyBooleanVerifiedGoogleEmailIsAvailableForRegistration() throws Exception {
        var data = json.createObjectNode().put("sub", "google-user").put("email", " Host@Example.Com ");
        assertThat(SocialProviderClient.readProfile(Provider.GOOGLE, data).email()).isEmpty();
        data.put("email_verified", "true");
        assertThat(SocialProviderClient.readProfile(Provider.GOOGLE, data).email()).isEmpty();
        data.put("email_verified", false);
        assertThat(SocialProviderClient.readProfile(Provider.GOOGLE, data).email()).isEmpty();
        data.put("email_verified", true);
        assertThat(SocialProviderClient.readProfile(Provider.GOOGLE, data).email()).isEqualTo("host@example.com");
    }

    @Test
    void naverContactCanBeAbsentOrInvalidWithoutLosingTheProviderIdentity() {
        var data = json.createObjectNode();
        var fields = data.putObject("response").put("id", "naver-user").put("email", "Host@Example.Com");
        assertThat(SocialProviderClient.readProfile(Provider.NAVER, data).email()).isEqualTo("host@example.com");
        for (String value : new String[]{"", "not-an-address", "User <host@example.com>", "group:a@example.com;", "a@b..com",
                "a@ex ample.com", "b".repeat(250) + "@example.com"}) {
            fields.put("email", value);
            var profile = SocialProviderClient.readProfile(Provider.NAVER, data);
            assertThat(profile.subject()).isEqualTo("naver-user");
            assertThat(profile.email()).isEmpty();
        }
    }
}
