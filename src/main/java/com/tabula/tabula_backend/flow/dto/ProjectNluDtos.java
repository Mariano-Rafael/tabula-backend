package com.tabula.tabula_backend.flow.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

public final class ProjectNluDtos {
    private ProjectNluDtos() {}

    public record Intent(@NotBlank @Pattern(regexp = "[A-Za-z0-9_]{1,128}") String name,
                         @NotNull @Size(max = 200) List<@NotBlank @Size(max = 1000) @Pattern(regexp = "[^\\r\\n]*") String> examples) {}
    public record EntityValue(@NotBlank @Size(max = 255) @Pattern(regexp = "[^\\r\\n]*") String value,
                              @NotNull @Size(max = 100) List<@NotBlank @Size(max = 255) @Pattern(regexp = "[^\\r\\n]*") String> synonyms) {}
    public record Entity(@NotBlank @Pattern(regexp = "[A-Za-z0-9_]{1,128}") String name,
                         @NotNull @Size(max = 200) List<@Valid @NotNull EntityValue> values) {}
    public record Library(@NotNull @Size(max = 500) List<@Valid @NotNull Intent> intents,
                          @NotNull @Size(max = 500) List<@Valid @NotNull Entity> entities) {}
    public record Stored(long revision, Library library) {}
    public record TestRequest(@NotBlank @Size(max = 2000) String text) {}
    public record TestCandidate(String intent, double score) {}
    public record TestMatchedEntity(String entity, String value, String matchedText) {}
    public record TestResponse(
            String intent,
            Double confidence,
            List<TestCandidate> candidates,
            List<TestMatchedEntity> matchedEntities,
            String provider,
            boolean hybridLlmUsed,
            long libraryRevision
    ) {}
}
