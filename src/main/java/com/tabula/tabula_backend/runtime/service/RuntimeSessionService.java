package com.tabula.tabula_backend.runtime.service;

import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import com.tabula.tabula_backend.flow.dto.ProjectAiSettingsDtos;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.flow.service.ProjectAiSettingsService;
import com.tabula.tabula_backend.flow.service.ProjectKnowledgeService;
import com.tabula.tabula_backend.flow.service.ProjectNluService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.LocalRuntime;
import com.tabula.tabula_backend.runtime.LocalRuntime.Result;
import com.tabula.tabula_backend.runtime.llm.AgentNodeService;
import com.tabula.tabula_backend.runtime.llm.GenerativeResponseService;
import com.tabula.tabula_backend.runtime.observability.TabulaMetrics;
import com.tabula.tabula_backend.runtime.webhook.WebhookExecutor;
import com.tabula.tabula_backend.runtime.nlu.LexicalNluClassifier;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier.Recognition;
import com.tabula.tabula_backend.runtime.nlu.NluUnavailableException;
import com.tabula.tabula_backend.runtime.repository.RuntimeDocumentStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class RuntimeSessionService {
    private final JdbcTemplate sql;
    private final TransactionTemplate tx;
    private final PortfolioService portfolios;
    private final SavedCanvasPreparationService preparation;
    private final EditorVersionService versions;
    private final RuntimeDocumentStore documents;
    private final FlowJsonCodec codec;
    private final ObjectMapper json;
    private final ProjectNluService nluLibraries;
    private final NluClassifier nluClassifier;
    private final GenerativeResponseService generativeResponses;
    private final WebhookExecutor webhookExecutor;
    private final ProjectAiSettingsService aiSettings;
    private final ProjectKnowledgeService knowledge;
    private final AgentNodeService agentNodes;
    private TabulaMetrics metrics;

    @Autowired(required = false)
    public void setMetrics(TabulaMetrics metrics) {
        this.metrics = metrics;
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, null, new LexicalNluClassifier(0.35, 0.05), null, null);
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, nluLibraries, nluClassifier, null, null);
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier,
                                 GenerativeResponseService generativeResponses) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, nluLibraries, nluClassifier, generativeResponses, null);
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier,
                                 GenerativeResponseService generativeResponses, WebhookExecutor webhookExecutor) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, nluLibraries, nluClassifier, generativeResponses, webhookExecutor, null);
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier,
                                 GenerativeResponseService generativeResponses, WebhookExecutor webhookExecutor,
                                 ProjectAiSettingsService aiSettings) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, nluLibraries, nluClassifier, generativeResponses, webhookExecutor, aiSettings, null);
    }

    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier,
                                 GenerativeResponseService generativeResponses, WebhookExecutor webhookExecutor,
                                 ProjectAiSettingsService aiSettings, ProjectKnowledgeService knowledge) {
        this(sql, manager, portfolios, preparation, versions, documents, codec, json, nluLibraries, nluClassifier, generativeResponses, webhookExecutor, aiSettings, knowledge, null);
    }

    @Autowired
    public RuntimeSessionService(JdbcTemplate sql, PlatformTransactionManager manager, PortfolioService portfolios,
                                 SavedCanvasPreparationService preparation, EditorVersionService versions,
                                 RuntimeDocumentStore documents, FlowJsonCodec codec, ObjectMapper json,
                                 ProjectNluService nluLibraries, NluClassifier nluClassifier,
                                 GenerativeResponseService generativeResponses, WebhookExecutor webhookExecutor,
                                 ProjectAiSettingsService aiSettings, ProjectKnowledgeService knowledge,
                                 AgentNodeService agentNodes) {
        this.sql = sql; this.tx = new TransactionTemplate(manager);
        // MySQL's default REPEATABLE READ may establish a stale snapshot before the
        // portfolio lock is acquired, hiding a concurrently committed idempotency key.
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.portfolios = portfolios;
        this.preparation = preparation; this.versions = versions; this.documents = documents; this.codec = codec; this.json = json;
        this.nluLibraries = nluLibraries;
        this.nluClassifier = nluClassifier == null ? new LexicalNluClassifier(0.35, 0.05) : nluClassifier;
        this.generativeResponses = generativeResponses;
        this.webhookExecutor = webhookExecutor;
        this.aiSettings = aiSettings;
        this.knowledge = knowledge;
        this.agentNodes = agentNodes;
    }

    public enum SessionStatus { OPEN, CLOSED }
    public record View(String id, String projectId, String flowId, String versionId, long versionRevision,
                       long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                       List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                       Recognition recognition, List<LocalRuntime.Option> options, Map<String, Object> context) {
        public View {
            options = options == null ? List.of() : List.copyOf(options);
            context = context == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(context));
        }
        public View(String id, String projectId, String flowId, String versionId, long versionRevision,
                    long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                    List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                    Recognition recognition, List<LocalRuntime.Option> options) {
            this(id, projectId, flowId, versionId, versionRevision, revision, state, outputs, visited, diagnostics, sessionStatus, recognition, options, Map.of());
        }
        public View(String id, String projectId, String flowId, String versionId, long versionRevision,
                    long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                    List<String> visited, List<LocalRuntime.Diagnostic> diagnostics) {
            this(id, projectId, flowId, versionId, versionRevision, revision, state, outputs, visited, diagnostics, SessionStatus.OPEN, null, List.of(), Map.of());
        }
        public View(String id, String projectId, String flowId, String versionId, long versionRevision,
                    long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                    List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus) {
            this(id, projectId, flowId, versionId, versionRevision, revision, state, outputs, visited, diagnostics, sessionStatus, null, List.of(), Map.of());
        }
        public View(String id, String projectId, String flowId, String versionId, long versionRevision,
                    long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                    List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                    Recognition recognition) {
            this(id, projectId, flowId, versionId, versionRevision, revision, state, outputs, visited, diagnostics, sessionStatus, recognition, List.of(), Map.of());
        }
    }
    public record HistoryItem(long revision, String text, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                              List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                              Recognition recognition, List<LocalRuntime.Option> options, Map<String, Object> context) {
        public HistoryItem {
            options = options == null ? List.of() : List.copyOf(options);
            context = context == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(context));
        }
        public HistoryItem(long revision, String text, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                           List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                           Recognition recognition, List<LocalRuntime.Option> options) {
            this(revision, text, state, outputs, visited, diagnostics, sessionStatus, recognition, options, Map.of());
        }
        public HistoryItem(long revision, String text, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                           List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus) {
            this(revision, text, state, outputs, visited, diagnostics, sessionStatus, null, List.of(), Map.of());
        }
        public HistoryItem(long revision, String text, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs,
                           List<String> visited, List<LocalRuntime.Diagnostic> diagnostics, SessionStatus sessionStatus,
                           Recognition recognition) {
            this(revision, text, state, outputs, visited, diagnostics, sessionStatus, recognition, List.of(), Map.of());
        }
    }
    public record Detail(View current, List<HistoryItem> history, boolean historyTruncated) {}
    public record Summary(String id, String projectId, String flowId, String versionId, long versionRevision,
                          long revision, LocalRuntime.Mode state, SessionStatus sessionStatus, String openedAt, String closedAt) {}
    public record Page<T>(List<T> items, int page, int size, long totalElements, long totalPages) {}
    public record IntentStat(String intent, long count, Double avgConfidence) {}
    public record EntityStat(String entity, long count) {}
    public record NodeFallbackStat(String nodeId, String nodeLabel, long totalTurns, long fallbackTurns, double fallbackRate) {}
    public record UnmatchedUtterance(String projectId, String text, long count, String lastNodeLabel, Double topScore, String suggestedIntent) {}
    public record Analytics(long totalSessions, long totalTurns, long recognizedTurns, long fallbackTurns,
                            Double fallbackRate, Double avgConfidence, List<IntentStat> topIntents, List<EntityStat> topEntities,
                            List<NodeFallbackStat> nodeFallbacks, List<UnmatchedUtterance> unmatchedUtterances) {
        public Analytics(long totalSessions, long totalTurns, long recognizedTurns, long fallbackTurns,
                         Double fallbackRate, Double avgConfidence, List<IntentStat> topIntents, List<EntityStat> topEntities) {
            this(totalSessions, totalTurns, recognizedTurns, fallbackTurns, fallbackRate, avgConfidence, topIntents, topEntities, List.of(), List.of());
        }
    }
    private record Event(String snapshotHash, long revision, String text, Result result, Recognition recognition) {
        Event(String snapshotHash, long revision, String text, Result result) {
            this(snapshotHash, revision, text, result, null);
        }
    }
    private record Session(String id, String project, String portfolio, String flow, String version, long versionRevision,
                           String checksum, String owner, String openedAt, String closedAt, String openHash, String snapshotId, String snapshotHash, long revision, Long closedRevision) {}
    private record Ref(long revision, String requestHash, String documentId, String documentHash) {}

    public View open(AccountPrincipal actor, String project, String flow, String version, long revision, String canvas, String requestKey) {
        requireActor(actor);
        portfolios.requireProjectOperation(actor, project, false);
        String key = key(requestKey);
        String checksum = codec.validate(canvas, FlowType.LOCAL);
        String requestHash = hash(json.writeValueAsString(List.of(flow, version, revision, checksum)));
        var prior = findOpen(project, actor.id(), key);
        if (prior.isPresent()) return openReplay(prior.get(), requestHash);
        var prepared = preparation.prepare(actor, project, flow, version, revision, canvas);
        var projectSettings = aiSettings == null ? ProjectAiSettingsDtos.Settings.defaults() : aiSettings.readInternal(project);
        var initialResult = generativeResponses == null ? prepared.initial()
                : generativeResponses.resolve(prepared.initial(), null, projectSettings,
                q -> knowledge == null ? List.of() : knowledge.searchInternal(project, q, 3));
        String id = UUID.randomUUID().toString(), snapshotId = UUID.randomUUID().toString(), eventId = UUID.randomUUID().toString();
        String snapshot = prepared.rawCanvas();
        String event = json.writeValueAsString(new Event(hash(snapshot), 1, null, initialResult));
        checkEventSize(event);
        documents.insert(snapshotId, prepared.portfolioId(), id, snapshot);
        documents.insert(eventId, prepared.portfolioId(), id, event);
        verifyCandidate(snapshotId, prepared.portfolioId(), id, snapshot);
        verifyCandidate(eventId, prepared.portfolioId(), id, event);
        try {
            return tx.execute(status -> {
                portfolios.requireProjectOperation(actor, project, false);
                var published = findOpenLocked(project, actor.id(), key);
                if (published.isPresent()) return openReplay(published.get(), requestHash);
                versions.lockRuntimeVersion(project, flow, version, revision, prepared.checksum());
                sql.update("INSERT INTO runtime_sessions(id,project_id,portfolio_id,flow_id,version_id,version_revision,version_checksum,created_by,open_key_hash,open_request_hash,snapshot_id,snapshot_hash,revision) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,1)",
                        id, project, prepared.portfolioId(), flow, version, revision, prepared.checksum(), actor.id(), key, requestHash, snapshotId, hash(snapshot));
                sql.update("INSERT INTO runtime_session_events(session_id,revision,key_hash,request_hash,document_id,document_hash) VALUES (?,1,?,?,?,?)",
                        id, hash("open:" + key), requestHash, eventId, hash(event));
                return view(session(id, false), 1, initialResult);
            });
        } catch (DuplicateKeyException ex) {
            return findOpen(project, actor.id(), key).map(s -> openReplay(s, requestHash)).orElseThrow(() -> ex);
        }
    }

    public View turn(AccountPrincipal actor, String id, String etag, String requestKey, String text) {
        requireActor(actor);
        // Separate turn keys from the internal opening-event namespace.
        String key = hash("turn:" + key(requestKey));
        long expected = revision(etag);
        if (text == null || text.isBlank() || text.length() > 10000) throw error(HttpStatus.BAD_REQUEST, "RUNTIME_INVALID_TEXT");
        String requestHash = hash(json.writeValueAsString(List.of(expected, text)));
        Session preliminary = session(id, false);
        authorize(actor, preliminary, false);
        // Run NLU classification outside the SQL session lock only when the current turn can actually use NLU.
        boolean skipNlu = preliminary.closedRevision() != null
                || preliminary.revision() != expected
                || eventByKeyUnlocked(id, key).isPresent();
        String bypassProvider = skipNlu ? null : nluBypassProviderUnlocked(preliminary, text);
        Recognition recognition = skipNlu ? null
                : bypassProvider != null ? Recognition.empty(bypassProvider, 0)
                : classifyOutsideLock(actor, preliminary.project(), text);
        return tx.execute(status -> {
            portfolios.requireProjectOperation(actor, preliminary.project(), false);
            Session s = session(id, true);
            if (!preliminary.project().equals(s.project()) || !actor.id().equals(s.owner())) {
                throw error(HttpStatus.NOT_FOUND, "RUNTIME_SESSION_NOT_FOUND");
            }
            var existing = eventByKey(s.id(), key);
            if (existing.isPresent()) {
                var ref = existing.get();
                if (!requestHash.equals(ref.requestHash())) throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
                snapshot(s);
                Event replayEvent = event(s, ref);
                return view(s, ref.revision(), replayEvent.result(), replayEvent.recognition());
            }
            if (s.revision() != expected) throw error(HttpStatus.PRECONDITION_FAILED, "RUNTIME_REVISION_MISMATCH");
            if (s.closedRevision() != null) throw error(HttpStatus.CONFLICT, "RUNTIME_SESSION_CLOSED");
            var previous = event(s, eventAt(s.id(), s.revision()));
            if (previous.result().state().mode() != LocalRuntime.Mode.WAITING) throw error(HttpStatus.CONFLICT, "RUNTIME_NOT_WAITING");
            String raw = snapshot(s);
            @SuppressWarnings("unchecked") var canvas = (Map<String, Object>) json.readerFor(Map.class)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).readValue(raw);
            var compilation = LocalRuntime.compile(canvas);
            if (!compilation.valid()) throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR");
            Recognition effective = recognition != null ? recognition : Recognition.empty(nluClassifier.providerName(), 0);
            var entityValues = new LinkedHashMap<String, String>();
            for (var matched : effective.matchedEntities()) {
                entityValues.putIfAbsent(matched.entity(), matched.value());
            }
            var input = new LocalRuntime.Input(text, effective.intent(), effective.entities(), entityValues);
            var projectSettings = aiSettings == null ? ProjectAiSettingsDtos.Settings.defaults() : aiSettings.readInternal(s.project());
            var activeAgent = compilation.graph().agentNode(previous.result().state().currentNodeId());
            LocalRuntime.Result result;
            if (activeAgent != null && agentNodes != null) {
                var agentResult = agentNodes.handleTurn(
                        compilation.graph(), previous.result().state(), activeAgent, input, projectSettings,
                        q -> knowledge == null ? List.of() : knowledge.searchInternal(s.project(), q, 3),
                        webhookExecutor
                );
                result = generativeResponses == null ? agentResult
                        : generativeResponses.resolve(agentResult, text, projectSettings,
                        q -> knowledge == null ? List.of() : knowledge.searchInternal(s.project(), q, 3));
            } else {
                var rawResult = LocalRuntime.resume(compilation.graph(), previous.result().state(), input, webhookExecutor);
                result = generativeResponses == null ? rawResult
                        : generativeResponses.resolve(rawResult, text, projectSettings,
                        q -> knowledge == null ? List.of() : knowledge.searchInternal(s.project(), q, 3));
            }
            long next = s.revision() + 1;
            String data = json.writeValueAsString(new Event(s.snapshotHash(), next, text, result, effective));
            checkEventSize(data);
            String docId = UUID.randomUUID().toString();
            documents.insert(docId, s.portfolio(), s.id(), data);
            verifyCandidate(docId, s.portfolio(), s.id(), data);
            sql.update("INSERT INTO runtime_session_events(session_id,revision,key_hash,request_hash,document_id,document_hash) VALUES (?,?,?,?,?,?)",
                    id, next, key, requestHash, docId, hash(data));
            sql.update("UPDATE runtime_sessions SET revision=? WHERE id=?", next, id);
            return view(s, next, result, effective);
        });
    }

    private String nluBypassProviderUnlocked(Session s, String text) {
        if (text == null || text.isBlank()) return null;
        try {
            Event prev = event(s, eventAt(s.id(), s.revision()));
            if (prev.result() == null || prev.result().state() == null || prev.result().state().mode() != LocalRuntime.Mode.WAITING) {
                return null;
            }
            String raw = snapshot(s);
            @SuppressWarnings("unchecked") var canvas = (Map<String, Object>) json.readerFor(Map.class)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                    .readValue(raw);
            var compilation = LocalRuntime.compile(canvas);
            if (!compilation.valid()) return null;
            String currentNodeId = prev.result().state().currentNodeId();
            if (compilation.graph().matchesOptionOnNode(currentNodeId, text)) return "option";
            if (!compilation.graph().requiresNluForTurn(currentNodeId, text)) return "direct";
            return null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private Recognition classifyOutsideLock(AccountPrincipal actor, String projectId, String text) {
        ProjectNluDtos.Stored stored = nluLibraries == null
                ? new ProjectNluDtos.Stored(0, new ProjectNluDtos.Library(List.of(), List.of()))
                : nluLibraries.read(actor, projectId);
        long startedAt = System.nanoTime();
        try {
            Recognition rec = nluClassifier.classify(projectId, text, stored.library(), stored.revision());
            if (aiSettings != null) {
                var settings = aiSettings.readInternal(projectId);
                rec = ProjectAiSettingsService.applyConfidenceThreshold(rec, settings.nluMinConfidence());
            }
            if (metrics != null) {
                boolean matched = rec != null && rec.intent() != null && !rec.intent().isBlank();
                String provider = rec != null && rec.provider() != null ? rec.provider() : nluClassifier.providerName();
                metrics.recordNluTurn(provider, matched, System.nanoTime() - startedAt);
            }
            return rec;
        } catch (NluUnavailableException ex) {
            throw new RuntimePreparationException(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_NLU_UNAVAILABLE",
                    "Classificador NLU indisponível; tente novamente.", List.of());
        }
    }

    public View close(AccountPrincipal actor, String id, String etag, String requestKey) {
        requireActor(actor);
        // Turn and close share the client key namespace, while opening is independent.
        String key = hash("turn:" + key(requestKey));
        long expected = revision(etag);
        String requestHash = hash("close:" + expected);
        Session preliminary = session(id, false);
        authorize(actor, preliminary, false);
        return tx.execute(status -> {
            portfolios.requireProjectOperation(actor, preliminary.project(), false);
            Session s = session(id, true);
            if (!preliminary.project().equals(s.project()) || !actor.id().equals(s.owner()))
                throw error(HttpStatus.NOT_FOUND, "RUNTIME_SESSION_NOT_FOUND");
            var existing = eventByKey(id, key);
            if (existing.isPresent()) {
                Ref ref = existing.get();
                if (!requestHash.equals(ref.requestHash())) throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
                snapshot(s);
                return view(s, ref.revision(), event(s, ref).result());
            }
            if (s.revision() != expected) throw error(HttpStatus.PRECONDITION_FAILED, "RUNTIME_REVISION_MISMATCH");
            if (s.closedRevision() != null) throw error(HttpStatus.CONFLICT, "RUNTIME_SESSION_CLOSED");
            snapshot(s);
            Ref previousRef = eventAt(id, s.revision());
            Result previous = event(s, previousRef).result();
            Result result = new Result(previous.state(), List.of(), List.of(), List.of());
            long next = s.revision() + 1;
            // The close event reuses the verified immutable preceding document. Its marker,
            // revision and idempotency record are published atomically in SQL.
            sql.update("INSERT INTO runtime_session_events(session_id,revision,key_hash,request_hash,document_id,document_hash) VALUES (?,?,?,?,?,?)",
                    id, next, key, requestHash, previousRef.documentId(), previousRef.documentHash());
            Instant closedAt = Instant.now();
            sql.update("UPDATE runtime_sessions SET revision=?, closed_revision=?, closed_at=? WHERE id=?", next, next, java.sql.Timestamp.from(closedAt), id);
            return new View(s.id(), s.project(), s.flow(), s.version(), s.versionRevision(), next,
                    result.state().mode(), result.outputs(), result.visited(), result.diagnostics(), SessionStatus.CLOSED);
        });
    }

    public Page<Summary> list(AccountPrincipal actor, String project, int page, int size) {
        requireActor(actor);
        long offset = offset(page, size);
        portfolios.requireProjectOperation(actor, project, true);
        long total = sql.queryForObject("SELECT COUNT(*) FROM runtime_sessions WHERE project_id=? AND created_by=?", Long.class, project, actor.id());
        var sessions = sql.query("SELECT * FROM runtime_sessions WHERE project_id=? AND created_by=? ORDER BY id LIMIT ? OFFSET ?",
                (rs, n) -> row(rs), project, actor.id(), size, offset);
        var items = new ArrayList<Summary>();
        for (Session s : sessions) {
            snapshot(s);
            var result = event(s, eventAt(s.id(), s.revision())).result();
            items.add(new Summary(s.id(), s.project(), s.flow(), s.version(), s.versionRevision(), s.revision(), result.state().mode(), sessionStatus(s, s.revision()), s.openedAt(), s.closedAt()));
        }
        return new Page<>(items, page, size, total, pages(total, size));
    }

    private List<Session> querySessions(String project, String ownerId, String flowId, Instant from, Instant to) {
        var query = new StringBuilder("SELECT * FROM runtime_sessions WHERE project_id=? AND created_by=?");
        var params = new ArrayList<Object>();
        params.add(project);
        params.add(ownerId);
        if (flowId != null && !flowId.isBlank()) {
            query.append(" AND flow_id=?");
            params.add(flowId);
        }
        if (from != null) {
            query.append(" AND opened_at>=?");
            params.add(java.sql.Timestamp.from(from));
        }
        if (to != null) {
            query.append(" AND opened_at<=?");
            params.add(java.sql.Timestamp.from(to));
        }
        query.append(" ORDER BY opened_at DESC LIMIT 500");
        return sql.query(query.toString(), (rs, n) -> row(rs), params.toArray());
    }

    private Map<String, String> extractNodeLabels(Session s) {
        var labels = new HashMap<String, String>();
        try {
            String raw = document(s, s.snapshotId(), s.snapshotHash());
            JsonNode root = json.readTree(raw);
            JsonNode nodes = root.path("nodes");
            if (nodes.isArray()) {
                for (JsonNode node : nodes) {
                    String id = node.path("id").asString("");
                    if (id.isBlank()) continue;
                    String label = node.path("data").path("label").asString("").strip();
                    labels.put(id, label.isBlank() ? id : label);
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to raw node IDs if the snapshot cannot be parsed
        }
        return labels;
    }

    private static final class UnmatchedAcc {
        final String displayText;
        long count;
        String lastNodeLabel;
        Double topScore;
        String suggestedIntent;

        UnmatchedAcc(String displayText) {
            this.displayText = displayText;
        }
    }

    public Analytics analytics(AccountPrincipal actor, String project, String flowId, Instant from, Instant to) {
        requireActor(actor);
        portfolios.requireProjectOperation(actor, project, true);
        var sessions = querySessions(project, actor.id(), flowId, from, to);

        long totalTurns = 0;
        long recognizedTurns = 0;
        long fallbackTurns = 0;
        double confidenceSum = 0.0;
        long confidenceCount = 0;
        var intentCounts = new HashMap<String, Long>();
        var intentConfSums = new HashMap<String, Double>();
        var intentConfCounts = new HashMap<String, Long>();
        var entityCounts = new HashMap<String, Long>();
        var nodeTotals = new HashMap<String, Long>();
        var nodeFallbacksMap = new HashMap<String, Long>();
        var nodeLabelsMap = new HashMap<String, String>();
        var unmatchedMap = new HashMap<String, UnmatchedAcc>();

        for (Session s : sessions) {
            var sessionNodeLabels = extractNodeLabels(s);
            var refs = sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND revision<=? ORDER BY revision ASC",
                    (rs, n) -> ref(rs), s.id(), s.revision());
            String activeNodeId = null;
            for (Ref ref : refs) {
                if (s.closedRevision() != null && s.closedRevision() == ref.revision()) continue;
                Event e = event(s, ref);
                String nextNodeId = e.result() != null && e.result().state() != null ? e.result().state().currentNodeId() : null;
                if (e.text() == null) {
                    activeNodeId = nextNodeId;
                    continue;
                }
                Recognition rec = e.recognition();
                if (rec != null && ("option".equals(rec.provider()) || "direct".equals(rec.provider()))) {
                    // Explicit option selection or non-NLU node bypasses NLU; do not count as an NLU fallback.
                    activeNodeId = nextNodeId;
                    continue;
                }
                totalTurns++;
                String nodeKey = activeNodeId != null && !activeNodeId.isBlank() ? activeNodeId : "__start__";
                String nodeLabel = activeNodeId != null && !activeNodeId.isBlank()
                        ? sessionNodeLabels.getOrDefault(activeNodeId, activeNodeId)
                        : "Início do fluxo";
                nodeLabelsMap.put(nodeKey, nodeLabel);
                nodeTotals.merge(nodeKey, 1L, Long::sum);
                boolean matched = rec != null && rec.intent() != null && !rec.intent().isBlank();
                if (matched) {
                    recognizedTurns++;
                    intentCounts.merge(rec.intent(), 1L, Long::sum);
                    if (rec.confidence() != null && Double.isFinite(rec.confidence())) {
                        confidenceSum += rec.confidence();
                        confidenceCount++;
                        intentConfSums.merge(rec.intent(), rec.confidence(), Double::sum);
                        intentConfCounts.merge(rec.intent(), 1L, Long::sum);
                    }
                } else {
                    fallbackTurns++;
                    nodeFallbacksMap.merge(nodeKey, 1L, Long::sum);
                    String stripped = e.text().strip();
                    if (!stripped.isBlank()) {
                        String normKey = stripped.toLowerCase(Locale.ROOT);
                        var acc = unmatchedMap.computeIfAbsent(normKey, k -> new UnmatchedAcc(stripped));
                        acc.count++;
                        acc.lastNodeLabel = nodeLabel;
                        if (rec != null && !rec.candidates().isEmpty()) {
                            var top = rec.candidates().getFirst();
                            if (acc.topScore == null || top.score() > acc.topScore) {
                                acc.topScore = round4(top.score());
                                acc.suggestedIntent = top.intent();
                            }
                        }
                    }
                }
                if (rec != null) {
                    for (String entity : rec.entities()) {
                        entityCounts.merge(entity, 1L, Long::sum);
                    }
                }
                activeNodeId = nextNodeId;
            }
        }

        Double fallbackRate = totalTurns > 0 ? round4((double) fallbackTurns / totalTurns) : null;
        Double avgConfidence = confidenceCount > 0 ? round4(confidenceSum / confidenceCount) : null;
        var topIntents = intentCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(8)
                .map(entry -> {
                    long cCount = intentConfCounts.getOrDefault(entry.getKey(), 0L);
                    Double avg = cCount > 0 ? round4(intentConfSums.getOrDefault(entry.getKey(), 0.0) / cCount) : null;
                    return new IntentStat(entry.getKey(), entry.getValue(), avg);
                })
                .toList();
        var topEntities = entityCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(8)
                .map(entry -> new EntityStat(entry.getKey(), entry.getValue()))
                .toList();
        var nodeFallbacks = nodeFallbacksMap.entrySet().stream()
                .filter(entry -> entry.getValue() > 0)
                .map(entry -> {
                    long fCount = entry.getValue();
                    long tCount = nodeTotals.getOrDefault(entry.getKey(), fCount);
                    double rate = tCount > 0 ? round4((double) fCount / tCount) : 0.0;
                    return new NodeFallbackStat(entry.getKey(), nodeLabelsMap.getOrDefault(entry.getKey(), entry.getKey()), tCount, fCount, rate);
                })
                .sorted(Comparator.comparingLong(NodeFallbackStat::fallbackTurns).reversed()
                        .thenComparing(Comparator.comparingDouble(NodeFallbackStat::fallbackRate).reversed())
                        .thenComparing(NodeFallbackStat::nodeLabel))
                .limit(8)
                .toList();
        var unmatchedUtterances = unmatchedMap.values().stream()
                .sorted(Comparator.comparingLong((UnmatchedAcc a) -> a.count).reversed()
                        .thenComparing(a -> a.displayText, String.CASE_INSENSITIVE_ORDER))
                .limit(15)
                .map(a -> new UnmatchedUtterance(project, a.displayText, a.count, a.lastNodeLabel, a.topScore, a.suggestedIntent))
                .toList();
        return new Analytics(sessions.size(), totalTurns, recognizedTurns, fallbackTurns, fallbackRate, avgConfidence,
                topIntents, topEntities, nodeFallbacks, unmatchedUtterances);
    }

    public String exportTranscriptsCsv(AccountPrincipal actor, String project, String flowId, Instant from, Instant to) {
        requireActor(actor);
        portfolios.requireProjectOperation(actor, project, true);
        var sessions = querySessions(project, actor.id(), flowId, from, to);
        var sb = new StringBuilder("\uFEFF");
        sb.append("sessao_id;projeto_id;fluxo_id;aberto_em;turno;mensagem_usuario;intencao;confianca;entidades;resposta_bot;no_atual;estado\r\n");
        for (Session s : sessions) {
            var sessionNodeLabels = extractNodeLabels(s);
            var refs = sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND revision<=? ORDER BY revision ASC",
                    (rs, n) -> ref(rs), s.id(), s.revision());
            for (Ref ref : refs) {
                if (s.closedRevision() != null && s.closedRevision() == ref.revision()) continue;
                Event e = event(s, ref);
                Recognition rec = e.recognition();
                String intent = rec != null && rec.intent() != null ? rec.intent() : "";
                String confidence = rec != null && rec.confidence() != null && Double.isFinite(rec.confidence())
                        ? Math.round(rec.confidence() * 100.0) + "%" : "";
                String entities = rec != null && !rec.entities().isEmpty()
                        ? rec.entities().stream().sorted().reduce((a, b) -> a + ", " + b).orElse("") : "";
                String botReply = e.result() != null && !e.result().outputs().isEmpty()
                        ? e.result().outputs().stream().map(LocalRuntime.Output::text).filter(Objects::nonNull)
                                .reduce((a, b) -> a + " | " + b).orElse("")
                        : "";
                String nodeId = e.result() != null && e.result().state() != null ? e.result().state().currentNodeId() : null;
                String nodeLabel = nodeId != null ? sessionNodeLabels.getOrDefault(nodeId, nodeId) : "";
                String mode = e.result() != null && e.result().state() != null && e.result().state().mode() != null
                        ? e.result().state().mode().name() : "";
                sb.append(csvCell(s.id())).append(';')
                        .append(csvCell(s.project())).append(';')
                        .append(csvCell(s.flow())).append(';')
                        .append(csvCell(s.openedAt())).append(';')
                        .append(ref.revision()).append(';')
                        .append(csvCell(e.text())).append(';')
                        .append(csvCell(intent)).append(';')
                        .append(csvCell(confidence)).append(';')
                        .append(csvCell(entities)).append(';')
                        .append(csvCell(botReply)).append(';')
                        .append(csvCell(nodeLabel)).append(';')
                        .append(csvCell(mode)).append("\r\n");
            }
        }
        return sb.toString();
    }

    private static String csvCell(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String safe = raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ');
        char first = safe.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t') {
            safe = "'" + safe;
        }
        if (safe.indexOf(';') >= 0 || safe.indexOf('"') >= 0) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    public Page<HistoryItem> events(AccountPrincipal actor, String id, int page, int size) {
        requireActor(actor);
        long offset = offset(page, size);
        Session s = session(id, false);
        authorize(actor, s, true);
        snapshot(s);
        var refs = sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND revision<=? ORDER BY revision ASC LIMIT ? OFFSET ?",
                (rs, n) -> ref(rs), id, s.revision(), size, offset);
        var items = new ArrayList<HistoryItem>();
        for (Ref ref : refs) items.add(historyItem(s, ref));
        long total = sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=? AND revision<=?", Long.class, id, s.revision());
        if (total != s.revision()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DOCUMENT_MISSING");
        return new Page<>(items, page, size, total, pages(total, size));
    }

    private static long offset(int page, int size) {
        if (page < 0 || page > 1_000_000 || size < 1 || size > 100) throw error(HttpStatus.BAD_REQUEST, "RUNTIME_INVALID_PAGE");
        return (long) page * size;
    }
    private static long pages(long total, int size) { return total / size + (total % size == 0 ? 0 : 1); }

    public Detail get(AccountPrincipal actor, String id) {
        requireActor(actor);
        Session s = session(id, false);
        authorize(actor, s, true);
        snapshot(s);
        var refs = sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND revision<=? ORDER BY revision DESC LIMIT 11",
                (rs, n) -> ref(rs), id, s.revision());
        if (refs.isEmpty() || refs.getFirst().revision() != s.revision()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DOCUMENT_MISSING");
        boolean truncated = refs.size() > 10;
        var items = new ArrayList<HistoryItem>();
        for (var r : refs.subList(0, Math.min(10, refs.size()))) {
            items.add(historyItem(s, r));
        }
        Collections.reverse(items);
        var current = items.getLast();
        return new Detail(new View(s.id(), s.project(), s.flow(), s.version(), s.versionRevision(), current.revision(), current.state(), current.outputs(), current.visited(), current.diagnostics(), current.sessionStatus(), current.recognition(), current.options(), current.context()), items, truncated);
    }

    private View openReplay(Session s, String requestHash) {
        if (!s.openHash().equals(requestHash)) throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        snapshot(s);
        return view(s, 1, event(s, eventAt(s.id(), 1)).result(), null);
    }
    private View view(Session s, long revision, Result result) {
        return view(s, revision, result, null);
    }
    private View view(Session s, long revision, Result result, Recognition recognition) {
        return new View(s.id(), s.project(), s.flow(), s.version(), s.versionRevision(), revision, result.state().mode(), result.outputs(), result.visited(), result.diagnostics(), sessionStatus(s, revision), recognition, result.options(), result.state().context());
    }
    private HistoryItem historyItem(Session s, Ref ref) {
        Event e = event(s, ref);
        var result = e.result();
        return new HistoryItem(ref.revision(), e.text(), result.state().mode(), result.outputs(), result.visited(), result.diagnostics(), sessionStatus(s, ref.revision()), e.recognition(), result.options(), result.state().context());
    }
    private static SessionStatus sessionStatus(Session s, long revision) {
        return s.closedRevision() != null && revision >= s.closedRevision() ? SessionStatus.CLOSED : SessionStatus.OPEN;
    }
    private Event event(Session s, Ref ref) {
        String data = document(s, ref.documentId(), ref.documentHash());
        try {
            Event event = json.readerFor(Event.class)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                    .without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(data);
            boolean closing = s.closedRevision() != null && s.closedRevision() == ref.revision();
            long documentRevision = closing ? ref.revision() - 1 : ref.revision();
            if (event == null || event.result() == null || event.revision() != documentRevision || !s.snapshotHash().equals(event.snapshotHash())) {
                throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR");
            }
            if (closing) {
                Result result = new Result(event.result().state(), List.of(), List.of(), List.of());
                return new Event(event.snapshotHash(), ref.revision(), null, result, null);
            }
            return event;
        } catch (RuntimeException ex) { throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR"); }
    }
    private String snapshot(Session s) {
        String raw = document(s, s.snapshotId(), s.snapshotHash());
        if (!codec.validate(raw, FlowType.LOCAL).equals(s.checksum())) throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR");
        return raw;
    }
    private void verifyCandidate(String id, String portfolio, String session, String expected) {
        String stored = documents.find(id, portfolio, session).orElseThrow(() -> error(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DOCUMENT_MISSING"));
        if (!hash(expected).equals(hash(stored))) throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR");
    }
    private String document(Session s, String id, String digest) {
        String raw = documents.find(id, s.portfolio(), s.id()).orElseThrow(() -> error(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DOCUMENT_MISSING"));
        if (!hash(raw).equals(digest)) throw error(HttpStatus.CONFLICT, "RUNTIME_INTEGRITY_ERROR");
        return raw;
    }
    private void authorize(AccountPrincipal actor, Session s, boolean allowArchived) {
        portfolios.requireProjectOperation(actor, s.project(), allowArchived);
        if (!actor.id().equals(s.owner())) throw error(HttpStatus.NOT_FOUND, "RUNTIME_SESSION_NOT_FOUND");
    }
    private Session session(String id, boolean lock) {
        return sql.query("SELECT * FROM runtime_sessions WHERE id=?" + (lock ? " FOR UPDATE" : ""), (rs, n) -> row(rs), id)
                .stream().findFirst().orElseThrow(() -> error(HttpStatus.NOT_FOUND, "RUNTIME_SESSION_NOT_FOUND"));
    }
    private Optional<Session> findOpen(String project, String owner, String key) {
        return sql.query("SELECT * FROM runtime_sessions WHERE project_id=? AND created_by=? AND open_key_hash=?", (rs, n) -> row(rs), project, owner, key).stream().findFirst();
    }
    private Optional<Session> findOpenLocked(String project, String owner, String key) {
        return sql.query("SELECT * FROM runtime_sessions WHERE project_id=? AND created_by=? AND open_key_hash=? FOR UPDATE", (rs, n) -> row(rs), project, owner, key).stream().findFirst();
    }
    private static Session row(java.sql.ResultSet r) throws java.sql.SQLException {
        long closed = r.getLong("closed_revision");
        Long closedRevision = r.wasNull() ? null : closed;
        var openedAt = r.getTimestamp("opened_at").toInstant().toString();
        var closedTimestamp = r.getTimestamp("closed_at");
        var closedAt = closedTimestamp == null ? null : closedTimestamp.toInstant().toString();
        return new Session(r.getString("id"), r.getString("project_id"), r.getString("portfolio_id"), r.getString("flow_id"), r.getString("version_id"), r.getLong("version_revision"), r.getString("version_checksum"), r.getString("created_by"), openedAt, closedAt, r.getString("open_request_hash"), r.getString("snapshot_id"), r.getString("snapshot_hash"), r.getLong("revision"), closedRevision);
    }
    private Optional<Ref> eventByKey(String session, String key) {
        return sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND key_hash=? FOR UPDATE", (rs, n) -> ref(rs), session, key).stream().findFirst();
    }
    private Optional<Ref> eventByKeyUnlocked(String session, String key) {
        return sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND key_hash=?", (rs, n) -> ref(rs), session, key).stream().findFirst();
    }
    private Ref eventAt(String session, long revision) {
        return sql.query("SELECT * FROM runtime_session_events WHERE session_id=? AND revision=?", (rs, n) -> ref(rs), session, revision).stream().findFirst()
                .orElseThrow(() -> error(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DOCUMENT_MISSING"));
    }
    private static Ref ref(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Ref(r.getLong("revision"), r.getString("request_hash"), r.getString("document_id"), r.getString("document_hash"));
    }
    private static void checkEventSize(String data) {
        if (data.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024) throw error(HttpStatus.PAYLOAD_TOO_LARGE, "RUNTIME_STATE_TOO_LARGE");
    }
    private static void requireActor(AccountPrincipal actor) {
        if (actor == null) throw error(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED");
    }
    private static String key(String value) {
        if (value == null || value.isBlank() || value.length() > 100 || value.codePoints().anyMatch(Character::isISOControl)) throw error(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY");
        return hash(value);
    }
    private static long revision(String etag) {
        if (etag == null) throw error(HttpStatus.PRECONDITION_REQUIRED, "RUNTIME_REVISION_REQUIRED");
        if (!etag.matches("\"[1-9][0-9]{0,17}\"")) throw error(HttpStatus.BAD_REQUEST, "RUNTIME_INVALID_ETAG");
        return Long.parseLong(etag.substring(1, etag.length() - 1));
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static RuntimePreparationException error(HttpStatus status, String code) {
        return new RuntimePreparationException(status, code, "Não foi possível concluir a operação do runtime.", List.of());
    }
}
