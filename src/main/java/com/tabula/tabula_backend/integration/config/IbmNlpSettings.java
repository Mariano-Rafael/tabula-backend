package com.tabula.tabula_backend.integration.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Configuration for the standalone IBM NLP sentiment service (global, resolved
 * from server environment / .env, not per-portfolio). Never serialize or log.
 */
@Component
public class IbmNlpSettings {
    @Value("${IBM_NLP_URL:}")
    private String url;

    @Value("${IBM_NLP_API_KEY:}")
    private String apiKey;

    @Value("${IBM_NLP_VERSION:2021-05-01}")
    private String version;

    public String url() {
        return url;
    }

    public String apiKey() {
        return apiKey;
    }

    public String version() {
        return version;
    }
}
