package com.tabula.tabula_backend.integration.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class SentimentDtos {
    private SentimentDtos() {
    }

    public record ScoreRequest(@NotBlank @Size(max = 4000) String text) {
    }

    /**
     * Normalized sentiment result. confidence is the raw numeric score returned
     * by the model (may be null when the model only returns a label).
     */
    public record SentimentView(String sentiment, Double confidence) {
    }
}
