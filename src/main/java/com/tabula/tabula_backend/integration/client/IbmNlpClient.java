package com.tabula.tabula_backend.integration.client;

import com.tabula.tabula_backend.integration.config.IbmNlpSettings;
import com.tabula.tabula_backend.integration.service.IntegrationException;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * Client for the IBM watsonx.ai online-deployment sentiment endpoint
 * ({@code ml.cloud.ibm.com/ml/v4/deployments/{id}/predictions}). Authenticates
 * with an IAM bearer token derived from {@code IBM_NLP_API_KEY}. Never logs the
 * API key or upstream bodies.
 */
@Component
public class IbmNlpClient {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final URI IAM = URI.create("https://iam.cloud.ibm.com/identity/token");

    private final RestClient http;
    private final ObjectMapper json;
    private final IbmNlpSettings settings;

    private String token;
    private Instant expiresAt = Instant.EPOCH;

    public IbmNlpClient(@Qualifier("ibmRestClient") RestClient http, ObjectMapper json, IbmNlpSettings settings) {
        this.http = http;
        this.json = json;
        this.settings = settings;
    }

    public Map<String, Object> score(String text) {
        if (settings.apiKey() == null || settings.apiKey().isBlank()) {
            throw new IntegrationException(HttpStatus.SERVICE_UNAVAILABLE, "NLP_CREDENTIAL_MISSING", "Credencial IBM NLP não configurada.");
        }
        URI endpoint = endpoint(settings.url());
        URI scoring = UriComponentsBuilder.fromUri(endpoint)
                .queryParam("version", settings.version()).build().encode().toUri();
        Map<String, Object> body = Map.of("input_data",
                List.of(Map.of("fields", List.of("texto"), "values", List.of(List.of(text)))));
        return exchange(http.post().uri(scoring)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body)));
    }

    private synchronized String token() {
        Instant now = Instant.now();
        if (token != null && now.isBefore(expiresAt)) {
            return token;
        }
        String form = "grant_type=" + URLEncoder.encode("urn:ibm:params:oauth:grant-type:apikey", StandardCharsets.UTF_8)
                + "&apikey=" + URLEncoder.encode(settings.apiKey(), StandardCharsets.UTF_8);
        Map<String, Object> response = exchange(http.post().uri(IAM)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form));
        Object value = response.get("access_token");
        Object expiry = response.get("expiration");
        if (!(value instanceof String text) || text.isBlank() || text.length() > 16384
                || text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || !(expiry instanceof Number number)) {
            throw invalidToken();
        }
        long ttl = number.longValue() - now.getEpochSecond();
        if (ttl <= 60) {
            throw invalidToken();
        }
        token = text;
        expiresAt = now.plusSeconds(Math.min(ttl, 3600) - 60);
        return token;
    }

    private static IntegrationException invalidToken() {
        return new IntegrationException(HttpStatus.BAD_GATEWAY, "NLP_INVALID_TOKEN_RESPONSE", "A IBM não retornou um token válido para NLP.");
    }

    private static URI endpoint(String value) {
        try {
            URI uri = URI.create(value);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                    || !uri.getHost().matches("[a-z0-9-]+\\.ml\\.cloud\\.ibm\\.com")
                    || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getRawPath() == null || uri.getRawPath().isBlank()) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (RuntimeException ex) {
            throw new IntegrationException(HttpStatus.SERVICE_UNAVAILABLE, "NLP_CONFIGURATION_INVALID",
                    "Configure uma URL pública HTTPS válida de predição IBM NLP.");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> exchange(RestClient.RequestHeadersSpec<?> request) {
        try {
            return request.accept(MediaType.APPLICATION_JSON).exchange((req, response) -> {
                int status = response.getStatusCode().value();
                byte[] body = response.getBody().readNBytes(MAX_BYTES + 1);
                if (status < 200 || status >= 300) {
                    throw upstream(status);
                }
                if (body.length > MAX_BYTES) {
                    throw new IntegrationException(HttpStatus.BAD_GATEWAY, "IBM_RESPONSE_TOO_LARGE", "Resposta IBM acima do limite permitido.");
                }
                try {
                    Object parsed = json.readerFor(Object.class).readValue(body);
                    if (!(parsed instanceof Map<?, ?>)) {
                        throw new IntegrationException(HttpStatus.BAD_GATEWAY, "NLP_INVALID_RESPONSE", "Resposta IBM de sentimento inválida.");
                    }
                    return (Map<String, Object>) parsed;
                } catch (IntegrationException ex) {
                    throw ex;
                } catch (RuntimeException ex) {
                    throw new IntegrationException(HttpStatus.BAD_GATEWAY, "NLP_INVALID_RESPONSE", "Resposta IBM de sentimento inválida.");
                }
            });
        } catch (IntegrationException ex) {
            throw ex;
        } catch (ResourceAccessException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException || cause instanceof java.net.SocketTimeoutException) {
                throw new IntegrationException(HttpStatus.GATEWAY_TIMEOUT, "IBM_TIMEOUT", "Tempo limite ao consultar a IBM.");
            }
            throw new IntegrationException(HttpStatus.SERVICE_UNAVAILABLE, "IBM_UNAVAILABLE", "Não foi possível conectar à IBM.");
        } catch (RestClientException ex) {
            throw new IntegrationException(HttpStatus.BAD_GATEWAY, "NLP_INVALID_RESPONSE", "Resposta IBM de sentimento inválida.");
        }
    }

    private IntegrationException upstream(int status) {
        String code = switch (status) {
            case 400, 422 -> "IBM_REQUEST_REJECTED";
            case 401 -> "IBM_AUTHENTICATION_FAILED";
            case 403 -> "IBM_PERMISSION_DENIED";
            case 404 -> "IBM_RESOURCE_NOT_FOUND";
            case 429 -> "IBM_RATE_LIMITED";
            default -> status >= 300 && status < 400 ? "IBM_REDIRECT_REJECTED" : "IBM_UPSTREAM_ERROR";
        };
        return new IntegrationException(status == 429 || status >= 500 ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY,
                code, "A IBM não confirmou a análise de sentimento.");
    }
}
