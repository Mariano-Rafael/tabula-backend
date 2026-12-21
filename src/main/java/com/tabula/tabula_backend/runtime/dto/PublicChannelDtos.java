package com.tabula.tabula_backend.runtime.dto;

import jakarta.validation.constraints.*;
import java.util.List;

public final class PublicChannelDtos {
    private PublicChannelDtos() {}

    public record CreateChannelRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Size(max = 36) String flowId,
            @NotBlank @Size(max = 36) String versionId,
            @Size(max = 1000) String allowedOrigins,
            @Size(max = 80) String widgetTitle,
            @Pattern(regexp = "^$|^#[0-9A-Fa-f]{6}$") String widgetColor
    ) {}

    public record ChannelView(
            String id,
            String projectId,
            String flowId,
            String versionId,
            String name,
            String tokenPrefix,
            String allowedOrigins,
            String widgetTitle,
            String widgetColor,
            boolean active,
            String createdAt,
            String revokedAt
    ) {}

    public record CreatedChannelView(
            ChannelView channel,
            String token
    ) {}

    public record PublicConfigResponse(
            String channelName,
            String widgetTitle,
            String widgetColor
    ) {}

    public record PublicMessageRequest(
            @NotBlank @Size(max = 2000) String text
    ) {}

    public record PublicOption(String id, String label) {}

    public record PublicChatResponse(
            String sessionId,
            String state,
            List<String> messages,
            List<PublicOption> options,
            String widgetTitle,
            String widgetColor
    ) {}
}
