package com.tabula.tabula_backend.runtime.controller;

import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.runtime.dto.PublicChannelDtos.*;
import com.tabula.tabula_backend.runtime.service.PublicChannelService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class PublicChannelController {
    private final PublicChannelService service;

    public PublicChannelController(PublicChannelService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/projects/{projectId}/channels")
    public ResponseEntity<List<ChannelView>> listChannels(@AuthenticationPrincipal AccountPrincipal actor,
                                                          @PathVariable UUID projectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(actor, projectId.toString()));
    }

    @PostMapping("/api/v1/projects/{projectId}/channels")
    public ResponseEntity<CreatedChannelView> createChannel(@AuthenticationPrincipal AccountPrincipal actor,
                                                            @PathVariable UUID projectId,
                                                            @Valid @RequestBody CreateChannelRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(service.create(actor, projectId.toString(), body));
    }

    @DeleteMapping("/api/v1/projects/{projectId}/channels/{channelId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeChannel(@AuthenticationPrincipal AccountPrincipal actor,
                              @PathVariable UUID projectId,
                              @PathVariable UUID channelId) {
        service.revoke(actor, projectId.toString(), channelId.toString());
    }

    @RequestMapping(value = "/api/v1/public/chat/**", method = RequestMethod.OPTIONS)
    public ResponseEntity<Void> preflight(@RequestHeader(value = "Origin", required = false) String origin) {
        HttpHeaders headers = corsHeaders(origin == null || origin.isBlank() ? "*" : origin);
        return ResponseEntity.noContent().headers(headers).build();
    }

    @GetMapping("/api/v1/public/chat/config")
    public ResponseEntity<PublicConfigResponse> publicConfig(HttpServletRequest req,
                                                             @RequestHeader(value = "Authorization", required = false) String auth,
                                                             @RequestHeader(value = "X-Tabula-Token", required = false) String tokenHeader,
                                                             @RequestHeader(value = "Origin", required = false) String origin) {
        var channel = resolvePublicChannel(auth, tokenHeader, origin, req.getRemoteAddr());
        return ResponseEntity.ok()
                .headers(corsHeaders(origin))
                .cacheControl(CacheControl.noStore())
                .body(new PublicConfigResponse(channel.name(), channel.widgetTitle(), channel.widgetColor()));
    }

    @PostMapping("/api/v1/public/chat/sessions")
    public ResponseEntity<PublicChatResponse> openPublicSession(HttpServletRequest req,
                                                                @RequestHeader(value = "Authorization", required = false) String auth,
                                                                @RequestHeader(value = "X-Tabula-Token", required = false) String tokenHeader,
                                                                @RequestHeader(value = "Origin", required = false) String origin) {
        var channel = resolvePublicChannel(auth, tokenHeader, origin, req.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(corsHeaders(origin))
                .cacheControl(CacheControl.noStore())
                .body(service.openSession(channel));
    }

    @PostMapping("/api/v1/public/chat/sessions/{sessionId}/messages")
    public ResponseEntity<PublicChatResponse> sendPublicMessage(HttpServletRequest req,
                                                                @PathVariable UUID sessionId,
                                                                @RequestHeader(value = "Authorization", required = false) String auth,
                                                                @RequestHeader(value = "X-Tabula-Token", required = false) String tokenHeader,
                                                                @RequestHeader(value = "Origin", required = false) String origin,
                                                                @Valid @RequestBody PublicMessageRequest body) {
        var channel = resolvePublicChannel(auth, tokenHeader, origin, req.getRemoteAddr());
        return ResponseEntity.ok()
                .headers(corsHeaders(origin))
                .cacheControl(CacheControl.noStore())
                .body(service.sendMessage(channel, sessionId.toString(), body.text()));
    }

    private PublicChannelService.ChannelRecord resolvePublicChannel(String auth, String tokenHeader, String origin, String remoteAddr) {
        String token = tokenHeader;
        if ((token == null || token.isBlank()) && auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = auth.substring(7).strip();
        }
        var channel = service.authenticateToken(token, remoteAddr);
        if (!service.isOriginAllowed(channel, origin)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Origem não autorizada para este canal.");
        }
        return channel;
    }

    private static HttpHeaders corsHeaders(String origin) {
        HttpHeaders h = new HttpHeaders();
        if (origin != null && !origin.isBlank()) {
            h.set("Access-Control-Allow-Origin", origin);
            h.set("Vary", "Origin");
        } else {
            h.set("Access-Control-Allow-Origin", "*");
        }
        h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Tabula-Token");
        h.set("Access-Control-Max-Age", "600");
        return h;
    }
}
