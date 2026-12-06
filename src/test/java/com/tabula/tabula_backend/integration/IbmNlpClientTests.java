package com.tabula.tabula_backend.integration;

import com.tabula.tabula_backend.integration.client.IbmNlpClient;
import com.tabula.tabula_backend.integration.config.IbmNlpSettings;
import com.tabula.tabula_backend.integration.service.IntegrationException;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class IbmNlpClientTests {
    private static final String URL = "https://us-south.ml.cloud.ibm.com/ml/v4/deployments/test/predictions";
    private static final String SCORING = URL + "?version=2021-05-01";
    private MockRestServiceServer server;
    private IbmNlpClient client;
    private IbmNlpSettings settings;

    @BeforeEach
    void setup() {
        settings = new IbmNlpSettings();
        ReflectionTestUtils.setField(settings, "url", URL);
        ReflectionTestUtils.setField(settings, "apiKey", "nlp-secret+&");
        ReflectionTestUtils.setField(settings, "version", "2021-05-01");
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new IbmNlpClient(builder.build(), JsonMapper.builder().build(), settings);
    }

    @Test
    void scorePostsInputDataWithBearerAndCachesToken() {
        String prediction = "{\"predictions\":[{\"fields\":[\"sentimento\",\"confianca\"],\"values\":[[\"NEGATIVO\",-0.8944]]}]}";
        server.expect(requestTo("https://iam.cloud.ibm.com/identity/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("apikey=nlp-secret%2B%26")))
                .andRespond(withSuccess("{\"access_token\":\"fake-token\",\"expiration\":" + Instant.now().plusSeconds(3600).getEpochSecond() + "}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(SCORING))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fake-token"))
                .andExpect(jsonPath("$.input_data[0].fields[0]").value("texto"))
                .andExpect(jsonPath("$.input_data[0].values[0][0]").value("O atendimento demorou demais."))
                .andRespond(withSuccess(prediction, MediaType.APPLICATION_JSON));
        // Second call must reuse the cached token: a second IAM request is NOT expected.
        server.expect(requestTo(SCORING))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fake-token"))
                .andRespond(withSuccess(prediction, MediaType.APPLICATION_JSON));

        var first = client.score("O atendimento demorou demais.");
        var second = client.score("O atendimento demorou demais.");

        assertThat(first.get("predictions")).isNotNull();
        assertThat(second.get("predictions")).isNotNull();
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 429, 500})
    void upstreamErrorsAreSanitizedAndNeverRetried(int status) {
        server.expect(requestTo("https://iam.cloud.ibm.com/identity/token"))
                .andRespond(withSuccess("{\"access_token\":\"fake-token\",\"expiration\":" + Instant.now().plusSeconds(3600).getEpochSecond() + "}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(SCORING))
                .andRespond(withStatus(HttpStatusCode.valueOf(status)).body("sensitive-upstream-body nlp-secret"));
        assertThatThrownBy(() -> client.score("Olá"))
                .isInstanceOf(IntegrationException.class)
                .hasMessageNotContaining("nlp-secret")
                .hasMessageNotContaining("sensitive-upstream-body");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://us-south.ml.cloud.ibm.com/ml/v4/deployments/test/predictions",
            "https://localhost/ml/v4/deployments/test/predictions",
            "https://us-south.ml.cloud.ibm.com.evil.test/ml/v4/deployments/test/predictions",
            "https://us-south.ml.cloud.ibm.com/ml/v4/deployments/test/predictions?x=1",
            "https://user:pass@us-south.ml.cloud.ibm.com/ml/v4/deployments/test/predictions",
            "https://127.0.0.1/ml/v4/deployments/test/predictions",
            "https://us-south.ml.cloud.ibm.com"})
    void unsafeEndpointsAreRejectedBeforeIam(String endpoint) {
        ReflectionTestUtils.setField(settings, "url", endpoint);
        assertThatThrownBy(() -> client.score("Olá"))
                .isInstanceOfSatisfying(IntegrationException.class,
                        ex -> assertThat(ex.code()).isEqualTo("NLP_CONFIGURATION_INVALID"));
        server.verify();
    }

    @Test
    void missingCredentialFailsBeforeAnyHttpCall() {
        ReflectionTestUtils.setField(settings, "apiKey", "  ");
        assertThatThrownBy(() -> client.score("Olá"))
                .isInstanceOfSatisfying(IntegrationException.class,
                        ex -> assertThat(ex.code()).isEqualTo("NLP_CREDENTIAL_MISSING"));
        server.verify();
    }

    @Test
    void malformedResponseIsRejected() {
        server.expect(requestTo("https://iam.cloud.ibm.com/identity/token"))
                .andRespond(withSuccess("{\"access_token\":\"fake-token\",\"expiration\":" + Instant.now().plusSeconds(3600).getEpochSecond() + "}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(SCORING))
                .andRespond(withSuccess("not json", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.score("Olá"))
                .isInstanceOfSatisfying(IntegrationException.class,
                        ex -> assertThat(ex.code()).isEqualTo("NLP_INVALID_RESPONSE"));
        server.verify();
    }
}
