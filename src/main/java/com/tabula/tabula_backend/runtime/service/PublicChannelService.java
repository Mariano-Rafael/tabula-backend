package com.tabula.tabula_backend.runtime.service;

import com.tabula.tabula_backend.flow.dto.ProjectAiSettingsDtos;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos;
import com.tabula.tabula_backend.flow.repository.ProjectNluStore;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowException;
import com.tabula.tabula_backend.flow.service.ProjectAiSettingsService;
import com.tabula.tabula_backend.flow.service.ProjectKnowledgeService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.LocalRuntime;
import com.tabula.tabula_backend.runtime.dto.PublicChannelDtos.*;
import com.tabula.tabula_backend.runtime.llm.AgentNodeService;
import com.tabula.tabula_backend.runtime.llm.GenerativeResponseService;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import com.tabula.tabula_backend.runtime.nlu.NluUnavailableException;
import com.tabula.tabula_backend.runtime.webhook.WebhookExecutor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

@Service
public class PublicChannelService {
    private static final int MAX_CHANNELS_PER_PROJECT = 30;
    private static final int MAX_PUBLIC_REQ_PER_MIN = 60;
    private static final int MAX_STATE_JSON_BYTES = 512 * 1024;
    private static final long WINDOW_MS = 60_000L;
    private static final SecureRandom RNG = new SecureRandom();

    private final JdbcTemplate sql;
    private final PortfolioService portfolios;
    private final EditorVersionService versions;
    private final ProjectNluStore nluStore;
    private final NluClassifier nluClassifier;
    private final ProjectAiSettingsService aiSettings;
    private final ProjectKnowledgeService knowledge;
    private final GenerativeResponseService generative;
    private final AgentNodeService agentNodes;
    private final WebhookExecutor webhooks;
    private final ObjectMapper json;

    private final Map<String, Deque<Long>> rateBuckets = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
                    return size() > 10_000;
                }
            }
    );

    public PublicChannelService(JdbcTemplate sql, PortfolioService portfolios, EditorVersionService versions,
                                ProjectNluStore nluStore, NluClassifier nluClassifier,
                                ProjectAiSettingsService aiSettings, ProjectKnowledgeService knowledge,
                                GenerativeResponseService generative, AgentNodeService agentNodes,
                                WebhookExecutor webhooks, ObjectMapper json) {
        this.sql = sql;
        this.portfolios = portfolios;
        this.versions = versions;
        this.nluStore = nluStore;
        this.nluClassifier = nluClassifier;
        this.aiSettings = aiSettings;
        this.knowledge = knowledge;
        this.generative = generative;
        this.agentNodes = agentNodes;
        this.webhooks = webhooks;
        this.json = json;
    }

    public record ChannelRecord(String id, String portfolioId, String projectId, String flowId, String versionId,
                                String name, String allowedOrigins, String widgetTitle, String widgetColor,
                                String canvasSnapshot, boolean active) {}

    public List<ChannelView> list(AccountPrincipal actor, String projectId) {
        portfolios.project(actor, projectId);
        return sql.query(
                "SELECT id, project_id, flow_id, version_id, name, token_prefix, allowed_origins, widget_title, widget_color, active, created_at, revoked_at " +
                        "FROM public_channels WHERE project_id = ? ORDER BY active DESC, created_at DESC",
                (rs, rowNum) -> mapView(rs.getString("id"), rs.getString("project_id"), rs.getString("flow_id"),
                        rs.getString("version_id"), rs.getString("name"), rs.getString("token_prefix"),
                        rs.getString("allowed_origins"), rs.getString("widget_title"), rs.getString("widget_color"),
                        rs.getBoolean("active"), rs.getTimestamp("created_at"), rs.getTimestamp("revoked_at")),
                projectId
        );
    }

    @Transactional
    public CreatedChannelView create(AccountPrincipal actor, String projectId, CreateChannelRequest req) {
        var project = portfolios.requireProjectEditing(actor, projectId);
        Integer existing = sql.queryForObject(
                "SELECT COUNT(*) FROM public_channels WHERE project_id = ? AND active = TRUE", Integer.class, projectId);
        if (existing != null && existing >= MAX_CHANNELS_PER_PROJECT) {
            throw new FlowException(HttpStatus.BAD_REQUEST, "CHANNEL_LIMIT_REACHED",
                    "Limite de " + MAX_CHANNELS_PER_PROJECT + " canais ativos por projeto atingido.");
        }
        var content = versions.read(actor, req.versionId());
        var ver = content.version();
        if (!projectId.equals(ver.projectId()) || !req.flowId().equals(ver.flowId())) {
            throw new FlowException(HttpStatus.BAD_REQUEST, "CHANNEL_VERSION_MISMATCH",
                    "A versão selecionada não pertence ao fluxo ou projeto informado.");
        }
        var compiled = compileRaw(content.rawJson());
        if (!compiled.valid()) {
            throw new FlowException(HttpStatus.UNPROCESSABLE_ENTITY, "CHANNEL_CANVAS_INVALID",
                    "Esta versão possui erros de compilação no fluxo. Valide o canvas antes de publicar.");
        }

        String rawToken = generateToken();
        String tokenHash = sha256Hex(rawToken);
        String tokenPrefix = rawToken.substring(0, Math.min(16, rawToken.length())) + "...";
        String channelId = UUID.randomUUID().toString();
        String origins = req.allowedOrigins() == null || req.allowedOrigins().isBlank() ? "*" : req.allowedOrigins().strip();
        String title = req.widgetTitle() == null || req.widgetTitle().isBlank() ? "Assistente Virtual" : req.widgetTitle().strip();
        String color = req.widgetColor() == null || req.widgetColor().isBlank() ? "#7c4dff" : req.widgetColor().strip();

        sql.update(
                "INSERT INTO public_channels (id, portfolio_id, project_id, flow_id, version_id, name, token_hash, token_prefix, allowed_origins, widget_title, widget_color, canvas_snapshot, active, created_by) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?)",
                channelId, project.portfolioId(), projectId, req.flowId(), req.versionId(), req.name().strip(),
                tokenHash, tokenPrefix, origins, title, color, content.rawJson(), actor.id()
        );
        ChannelView view = new ChannelView(channelId, projectId, req.flowId(), req.versionId(), req.name().strip(),
                tokenPrefix, origins, title, color, true, Instant.now().toString(), null);
        return new CreatedChannelView(view, rawToken);
    }

    @Transactional
    public void revoke(AccountPrincipal actor, String projectId, String channelId) {
        portfolios.requireProjectEditing(actor, projectId);
        int updated = sql.update(
                "UPDATE public_channels SET active = FALSE, revoked_at = CURRENT_TIMESTAMP WHERE id = ? AND project_id = ? AND active = TRUE",
                channelId, projectId
        );
        if (updated == 0) {
            throw new FlowException(HttpStatus.NOT_FOUND, "CHANNEL_NOT_FOUND", "Canal não encontrado ou já revogado.");
        }
    }

    public ChannelRecord authenticateToken(String rawToken, String clientKey) {
        String safeClient = (clientKey == null || clientKey.isBlank()) ? "unknown" : clientKey.strip();
        // Enforce IP-based rate limit before hitting the database to block invalid-token brute force.
        enforceRateLimit("ip:" + safeClient);
        if (rawToken == null || rawToken.isBlank() || !rawToken.startsWith("tbl_live_")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token de canal ausente ou inválido.");
        }
        String hash = sha256Hex(rawToken.strip());
        ChannelRecord channel = sql.query(
                "SELECT id, portfolio_id, project_id, flow_id, version_id, name, allowed_origins, widget_title, widget_color, canvas_snapshot, active " +
                        "FROM public_channels WHERE token_hash = ? AND active = TRUE",
                (rs, rowNum) -> new ChannelRecord(
                        rs.getString("id"), rs.getString("portfolio_id"), rs.getString("project_id"),
                        rs.getString("flow_id"), rs.getString("version_id"), rs.getString("name"),
                        rs.getString("allowed_origins"), rs.getString("widget_title"), rs.getString("widget_color"),
                        rs.getString("canvas_snapshot"), rs.getBoolean("active")
                ),
                hash
        ).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token inválido ou revogado."));
        enforceRateLimit(channel.id() + ":" + safeClient);
        return channel;
    }

    public boolean isOriginAllowed(ChannelRecord channel, String origin) {
        if (origin == null || origin.isBlank()) return true;
        String allowed = channel.allowedOrigins() == null ? "*" : channel.allowedOrigins().strip();
        if ("*".equals(allowed)) return true;
        for (String part : allowed.split(",")) {
            if (part.strip().equalsIgnoreCase(origin.strip())) return true;
        }
        return false;
    }

    public PublicChatResponse openSession(ChannelRecord channel) {
        var compiled = compileRaw(channel.canvasSnapshot());
        if (!compiled.valid()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Fluxo publicado inválido.");
        }
        var raw = LocalRuntime.start(compiled.graph(), Map.of(), webhooks);
        var settings = aiSettings == null ? ProjectAiSettingsDtos.Settings.defaults() : aiSettings.readInternal(channel.projectId());
        var resolved = generative == null ? raw : generative.resolve(
                raw, null, settings, q -> knowledge == null ? List.of() : knowledge.searchInternal(channel.projectId(), q, 3));

        String sessionId = UUID.randomUUID().toString();
        boolean closed = resolved.state().mode() != LocalRuntime.Mode.WAITING;
        String serializedState = serializeStateBounded(resolved.state());
        sql.update(
                "INSERT INTO public_channel_sessions (id, channel_id, project_id, state_json, closed) VALUES (?, ?, ?, ?, ?)",
                sessionId, channel.id(), channel.projectId(), serializedState, closed
        );
        return toResponse(sessionId, resolved, channel);
    }

    public PublicChatResponse sendMessage(ChannelRecord channel, String sessionId, String text) {
        var rows = sql.query(
                "SELECT state_json, closed FROM public_channel_sessions WHERE id = ? AND channel_id = ?",
                (rs, rowNum) -> Map.entry(rs.getString("state_json"), rs.getBoolean("closed")),
                sessionId, channel.id()
        );
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sessão não encontrada.");
        }
        if (rows.getFirst().getValue()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Esta conversa já foi encerrada.");
        }
        String previousStateJson = rows.getFirst().getKey();
        LocalRuntime.State prevState = json.readValue(previousStateJson, LocalRuntime.State.class);
        var compiled = compileRaw(channel.canvasSnapshot());
        if (!compiled.valid()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Fluxo publicado inválido.");
        }

        var settings = aiSettings == null ? ProjectAiSettingsDtos.Settings.defaults() : aiSettings.readInternal(channel.projectId());
        NluClassifier.Recognition rec = !compiled.graph().requiresNluForTurn(prevState.currentNodeId(), text)
                ? NluClassifier.Recognition.empty(compiled.graph().matchesOptionOnNode(prevState.currentNodeId(), text) ? "option" : "direct", 0)
                : classifyPublic(channel, text, settings.nluMinConfidence());
        var entityValues = new LinkedHashMap<String, String>();
        for (var matched : rec.matchedEntities()) {
            entityValues.putIfAbsent(matched.entity(), matched.value());
        }
        var input = new LocalRuntime.Input(text.strip(), rec.intent(), rec.entities(), entityValues);

        var activeAgent = compiled.graph().agentNode(prevState.currentNodeId());
        LocalRuntime.Result resolved;
        if (activeAgent != null && agentNodes != null) {
            var agentRes = agentNodes.handleTurn(
                    compiled.graph(), prevState, activeAgent, input, settings,
                    q -> knowledge == null ? List.of() : knowledge.searchInternal(channel.projectId(), q, 3),
                    webhooks
            );
            resolved = generative == null ? agentRes : generative.resolve(
                    agentRes, text, settings, q -> knowledge == null ? List.of() : knowledge.searchInternal(channel.projectId(), q, 3));
        } else {
            var raw = LocalRuntime.resume(compiled.graph(), prevState, input, webhooks);
            resolved = generative == null ? raw : generative.resolve(
                    raw, text, settings, q -> knowledge == null ? List.of() : knowledge.searchInternal(channel.projectId(), q, 3));
        }

        boolean closed = resolved.state().mode() != LocalRuntime.Mode.WAITING;
        String nextStateJson = serializeStateBounded(resolved.state());
        int updated = sql.update(
                "UPDATE public_channel_sessions SET state_json = ?, closed = ? WHERE id = ? AND channel_id = ? AND state_json = ?",
                nextStateJson, closed, sessionId, channel.id(), previousStateJson
        );
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mensagem concorrente detectada. Tente enviar novamente.");
        }
        return toResponse(sessionId, resolved, channel);
    }

    private String serializeStateBounded(LocalRuntime.State state) {
        String serialized = json.writeValueAsString(state);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_STATE_JSON_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Estado da sessão excedeu o limite permitido.");
        }
        return serialized;
    }

    private NluClassifier.Recognition classifyPublic(ChannelRecord channel, String text, double minConfidence) {
        ProjectNluDtos.Stored stored = nluStore == null
                ? new ProjectNluDtos.Stored(0, new ProjectNluDtos.Library(List.of(), List.of()))
                : nluStore.find(channel.portfolioId(), channel.projectId())
                        .orElseGet(() -> new ProjectNluDtos.Stored(0, new ProjectNluDtos.Library(List.of(), List.of())));
        try {
            var rec = nluClassifier.classify(channel.projectId(), text.strip(), stored.library(), stored.revision());
            return ProjectAiSettingsService.applyConfidenceThreshold(rec, minConfidence);
        } catch (NluUnavailableException ex) {
            return NluClassifier.Recognition.empty("unavailable", stored.revision());
        }
    }

    @SuppressWarnings("unchecked")
    private LocalRuntime.Compilation compileRaw(String rawJson) {
        Map<String, Object> canvas = (Map<String, Object>) json.readerFor(Map.class)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readValue(rawJson);
        return LocalRuntime.compile(canvas);
    }

    private PublicChatResponse toResponse(String sessionId, LocalRuntime.Result result, ChannelRecord channel) {
        var messages = result.outputs().stream()
                .map(LocalRuntime.Output::text)
                .filter(t -> t != null && !t.isBlank())
                .toList();
        var options = result.options().stream()
                .map(o -> new PublicOption(o.id(), o.label()))
                .toList();
        return new PublicChatResponse(sessionId, result.state().mode().name(), messages, options,
                channel.widgetTitle(), channel.widgetColor());
    }

    private void enforceRateLimit(String key) {
        long now = Instant.now().toEpochMilli();
        synchronized (rateBuckets) {
            Deque<Long> bucket = rateBuckets.computeIfAbsent(key, ignored -> new ArrayDeque<>());
            while (!bucket.isEmpty() && now - bucket.peekFirst() > WINDOW_MS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= MAX_PUBLIC_REQ_PER_MIN) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Limite de requisições atingido. Tente novamente em instantes.");
            }
            bucket.addLast(now);
        }
    }

    private static ChannelView mapView(String id, String projectId, String flowId, String versionId, String name,
                                       String tokenPrefix, String allowedOrigins, String widgetTitle, String widgetColor,
                                       boolean active, Timestamp createdAt, Timestamp revokedAt) {
        return new ChannelView(id, projectId, flowId, versionId, name, tokenPrefix, allowedOrigins,
                widgetTitle, widgetColor, active,
                createdAt == null ? "" : createdAt.toInstant().toString(),
                revokedAt == null ? null : revokedAt.toInstant().toString());
    }

    private static String generateToken() {
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        return "tbl_live_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
