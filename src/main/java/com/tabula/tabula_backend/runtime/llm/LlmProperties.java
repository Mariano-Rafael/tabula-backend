package com.tabula.tabula_backend.runtime.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.runtime.llm")
public class LlmProperties {
    private boolean enabled = false;
    private String baseUrl = "https://api.groq.com/openai/v1";
    private String apiKey = "";
    private String model = "llama-3.1-8b-instant";
    private int timeoutSeconds = 15;
    private boolean nluFallbackEnabled = true;
    private double nluMinScore = 0.45;
    private double nluConfidenceThreshold = 0.80;
    private int nluMaxCandidates = 6;

    public boolean isConfigured() {
        boolean hasBaseUrl = baseUrl != null && !baseUrl.isBlank();
        boolean hasModel = model != null && !model.isBlank();
        boolean hasKey = apiKey != null && !apiKey.isBlank();
        // Auto-enable when API key is provided, or allow local keyless endpoints (e.g. Ollama) when enabled=true.
        return hasBaseUrl && hasModel && (hasKey || enabled);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey == null ? "" : apiKey.strip();
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model == null ? "" : model.strip();
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds > 0 ? timeoutSeconds : 15;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public boolean isNluFallbackEnabled() {
        return nluFallbackEnabled;
    }

    public void setNluFallbackEnabled(boolean nluFallbackEnabled) {
        this.nluFallbackEnabled = nluFallbackEnabled;
    }

    public double getNluMinScore() {
        return nluMinScore;
    }

    public void setNluMinScore(double nluMinScore) {
        this.nluMinScore = nluMinScore;
    }

    public double getNluConfidenceThreshold() {
        return nluConfidenceThreshold;
    }

    public void setNluConfidenceThreshold(double nluConfidenceThreshold) {
        this.nluConfidenceThreshold = nluConfidenceThreshold;
    }

    public int getNluMaxCandidates() {
        return nluMaxCandidates > 0 ? nluMaxCandidates : 6;
    }

    public void setNluMaxCandidates(int nluMaxCandidates) {
        this.nluMaxCandidates = nluMaxCandidates;
    }
}
