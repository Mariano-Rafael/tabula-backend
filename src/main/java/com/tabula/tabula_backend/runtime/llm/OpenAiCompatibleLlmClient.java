package com.tabula.tabula_backend.runtime.llm;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class OpenAiCompatibleLlmClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private final LlmProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public OpenAiCompatibleLlmClient(LlmProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public boolean isConfigured() {
        return properties.isConfigured();
    }

    @Override
    public Optional<String> complete(String systemPrompt, String userPrompt, double temperature, int maxTokens) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        try {
            var payload = new LinkedHashMap<String, Object>();
            payload.put("model", properties.getModel());
            payload.put("temperature", temperature);
            payload.put("max_tokens", maxTokens);
            payload.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)
            ));

            String body = mapper.writeValueAsString(payload);
            var builder = HttpRequest.newBuilder(URI.create(properties.getBaseUrl() + "/chat/completions"))
                    .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + properties.getApiKey());
            }

            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("LLM request failed with status {} (model={})", response.statusCode(), properties.getModel());
                return Optional.empty();
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode choice = root.path("choices").path(0);
            JsonNode content = choice.path("message").path("content");
            if (content.isMissingNode() || content.isNull()) {
                log.warn("LLM returned empty content (finish_reason={}, model={})",
                        choice.path("finish_reason").asString("unknown"), properties.getModel());
                return Optional.empty();
            }
            String text = content.asString("").strip();
            // Strip optional <think>...</think> blocks from reasoning models (e.g. Qwen3).
            text = text.replaceAll("(?s)<think>.*?</think>", "").strip();
            if (text.isBlank()) {
                log.warn("LLM returned blank content after stripping think tags (finish_reason={}, model={})",
                        choice.path("finish_reason").asString("unknown"), properties.getModel());
                return Optional.empty();
            }
            return Optional.of(text);
        } catch (Exception ex) {
            log.warn("LLM request error (model={}): {}", properties.getModel(), ex.getMessage());
            return Optional.empty();
        }
    }
}
