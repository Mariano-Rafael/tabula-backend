package com.tabula.tabula_backend.runtime.llm;

import java.util.Optional;

public interface LlmClient {
    boolean isConfigured();

    Optional<String> complete(String systemPrompt, String userPrompt, double temperature, int maxTokens);
}
