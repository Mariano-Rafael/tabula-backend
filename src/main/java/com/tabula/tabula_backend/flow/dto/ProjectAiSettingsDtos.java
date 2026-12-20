package com.tabula.tabula_backend.flow.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class ProjectAiSettingsDtos {
    private ProjectAiSettingsDtos() {}

    public record Settings(
            @NotNull @Size(max = 4000) String systemPrompt,
            @NotNull @DecimalMin("0.30") @DecimalMax("0.98") Double nluMinConfidence,
            @NotNull @DecimalMin("0.00") @DecimalMax("1.00") Double defaultTemperature,
            @NotNull @Min(64) @Max(4096) Integer defaultMaxTokens
    ) {
        public static Settings defaults() {
            return new Settings("", 0.80, 0.40, 1024);
        }
    }
}
