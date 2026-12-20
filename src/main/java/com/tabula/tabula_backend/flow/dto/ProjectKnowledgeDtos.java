package com.tabula.tabula_backend.flow.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

public final class ProjectKnowledgeDtos {
    private ProjectKnowledgeDtos() {}

    public record DocumentRequest(
            @NotBlank @Size(max = 160) String title,
            @Size(max = 80) String category,
            @NotBlank @Size(max = 30000) String content,
            Boolean enabled
    ) {}

    public record DocumentView(
            String id,
            String projectId,
            String title,
            String category,
            String content,
            boolean enabled,
            String updatedAt
    ) {}

    public record SearchRequest(
            @NotBlank @Size(max = 1000) String query
    ) {}

    public record Snippet(
            String documentId,
            String title,
            String category,
            String excerpt,
            double score
    ) {}

    public record SearchResponse(
            List<Snippet> snippets
    ) {}
}
