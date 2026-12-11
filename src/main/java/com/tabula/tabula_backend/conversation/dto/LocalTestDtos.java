package com.tabula.tabula_backend.conversation.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;

public final class LocalTestDtos {
    private LocalTestDtos() {}

    public record Create(@NotNull UUID id, @NotNull UUID flowId, UUID versionId,
                         @Min(1) Long versionRevision, boolean canvasDirty) {}
    public record Option(@NotBlank @Size(max = 1024) String id, @NotBlank @Size(max = 1000) String label) {}
    public record Message(@NotNull UUID id, @Min(1) long sequence,
                          @NotBlank @Pattern(regexp = "user|bot") String role,
                          @Size(max = 10000) @NotNull String text,
                          @Size(max = 1024) String nodeId,
                          @Size(max = 100) List<@Valid Option> options) {}
    public record Stats(long total, long active, long closed) {}
    public record View(String id, String projectId, String flowId, String versionId, Long versionRevision,
                       boolean canvasDirty, String createdBy, String state, String openedAt, String closedAt,
                       String source) {}
}
