package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.runtime.webhook.WebhookExecutor;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Pure, deterministic prototype for local canvas execution. No persistence or NLP.
 * Compile once, then start and resume with already recognized intents/entities.
 */
public final class LocalRuntime {
    private static final int MAX_NODES = 5000;
    private static final int MAX_EDGES = 20000;
    private static final int MAX_PARENT_DEPTH = 64;
    private static final int MAX_STEPS = 500;
    private static final int MAX_WEBHOOKS_PER_TURN = 5;
    private static final String DEFAULT_HANDLE = "__tabula_default_output__";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final Pattern VAR_TOKEN = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]{0,127})");
    private static final Pattern ENTITY_TOKEN = Pattern.compile("@([A-Za-z_][A-Za-z0-9_]{0,127})");
    private static final Pattern COMPARISON = Pattern.compile(
            "^\\$([A-Za-z0-9_]{1,128})\\s*(==|!=|>=|<=|>|<)\\s*(?:\"([^\"\\\\]*)\"|'([^'\\\\]*)'|\\$([A-Za-z0-9_]{1,128})|(true|false)|(-?\\d+(?:\\.\\d+)?))$");
    private static final Pattern REFERENCE = Pattern.compile("^(!)?\\$([A-Za-z0-9_]{1,128})$");
    private static final ObjectMapper WEBHOOK_JSON = new ObjectMapper();

    private LocalRuntime() {}

    public enum Mode { WAITING, FINISHED, DIAGNOSTIC }
    public record Diagnostic(String code, String elementId) {}
    public record Output(String nodeId, String text, boolean generative, Integer generativeMaxTokens, String generativeLevel) {
        public Output(String nodeId, String text) {
            this(nodeId, text, false, null, null);
        }
        public Output(String nodeId, String text, boolean generative) {
            this(nodeId, text, generative, null, null);
        }
    }
    public record Option(String id, String label) {}
    public record AgentExit(String id, String label, String description) {}
    public record AgentConfig(String objective, String greeting, int maxTurns, boolean useKnowledge,
                              List<String> captureVars, String level, Integer maxTokens) {}
    public record AgentNodeView(String id, AgentConfig config, List<AgentExit> exits) {}
    public record State(String currentNodeId, Mode mode, Map<String, Object> context) {
        public State {
            Objects.requireNonNull(mode);
            context = immutableJsonMap(context);
        }
    }
    public record Input(String text, String intent, Set<String> entities, Map<String, String> entityValues) {
        public Input(String text, String intent, Set<String> entities) {
            this(text, intent, entities, Map.of());
        }
        public Input {
            entities = entities == null ? Set.of() : Set.copyOf(entities);
            entityValues = entityValues == null ? Map.of() : Map.copyOf(entityValues);
        }
        public static Input empty() { return new Input(null, null, Set.of(), Map.of()); }
    }
    public record Result(State state, List<Output> outputs, List<String> visited, List<Diagnostic> diagnostics, List<Option> options) {
        public Result(State state, List<Output> outputs, List<String> visited, List<Diagnostic> diagnostics) {
            this(state, outputs, visited, diagnostics, List.of());
        }
        public Result {
            outputs = List.copyOf(outputs);
            visited = List.copyOf(visited);
            diagnostics = List.copyOf(diagnostics);
            options = options == null ? List.of() : List.copyOf(options);
        }
    }
    public record Compilation(Graph graph, List<Diagnostic> diagnostics) {
        public Compilation { diagnostics = List.copyOf(diagnostics); }
        public boolean valid() { return graph != null; }
    }

    /** Immutable compiled graph; constructible only by the compiler. */
    public static final class Graph {
        private final Map<String, Node> nodes;
        private final String start;
        private final Map<String, Object> initialContext;
        private final List<String> openNodes;
        private Graph(Map<String, Node> nodes, String start, Map<String, Object> initialContext, List<String> openNodes) {
            this.nodes = Map.copyOf(nodes);
            this.start = start;
            this.initialContext = immutableJsonMap(initialContext);
            this.openNodes = List.copyOf(openNodes);
        }

        public AgentNodeView agentNode(String nodeId) {
            if (nodeId == null) return null;
            Node node = nodes.get(nodeId);
            if (node == null || node.agent() == null) return null;
            var exits = node.options().stream()
                    .map(opt -> new AgentExit(opt.id(), opt.label(), opt.response()))
                    .toList();
            return new AgentNodeView(node.id(), node.agent(), exits);
        }

        public boolean matchesOptionOnNode(String nodeId, String text) {
            if (nodeId == null || text == null || text.isBlank()) return false;
            Node node = nodes.get(nodeId);
            return node != null && node.isOptions() && matchOption(node.selectableOptions(), text) != null;
        }

        public boolean requiresNluForTurn(String nodeId, String text) {
            if (nodeId == null) return false;
            Node current = nodes.get(nodeId);
            if (current == null) return false;
            if (current.agent() != null) return false;
            if (current.isOptions() && text != null && !text.isBlank() && matchOption(current.selectableOptions(), text) != null) {
                return false;
            }
            for (Edge edge : current.children()) {
                if (edge.fallback()) continue;
                Node child = nodes.get(edge.target());
                if (child != null && usesNluCondition(child.condition())) return true;
            }
            for (String openId : openNodes) {
                if (openId.equals(current.id())) continue;
                Node openNode = nodes.get(openId);
                if (openNode != null && usesNluCondition(openNode.condition())) return true;
            }
            return false;
        }

        private static boolean usesNluCondition(Condition condition) {
            if (condition == null) return false;
            if (condition.kind() == ConditionKind.INTENT || condition.kind() == ConditionKind.ENTITY) return true;
            for (Condition child : condition.children()) {
                if (usesNluCondition(child)) return true;
            }
            return false;
        }
    }
    private enum Behavior { WAIT, ADVANCE }
    private enum ConditionKind { BOOLEAN, INTENT, ENTITY, REFERENCE, NOT_REFERENCE, COMPARE, AND, OR, NOT }
    private enum CompareOp { EQ, NE, GT, GE, LT, LE }
    private enum RhsKind { STRING, BOOLEAN, NUMBER, VARIABLE }
    private record Condition(ConditionKind kind, String name, CompareOp op, RhsKind rhsKind, String expected, List<Condition> children) {
        Condition(ConditionKind kind, String name, CompareOp op, RhsKind rhsKind, String expected) {
            this(kind, name, op, rhsKind, expected, List.of());
        }
        Condition(ConditionKind kind, String name, String expected) {
            this(kind, name, null, null, expected, List.of());
        }
        static Condition composite(ConditionKind kind, List<Condition> children) {
            return new Condition(kind, null, null, null, null, List.copyOf(children));
        }
    }
    private record Edge(String target, String sourceHandle, boolean fallback) {}
    private record Position(double x, double y) {}
    private record NodeOption(String id, String label, String response) {}
    private record ReaskConfig(String message, int maxRetries) {}
    private record WebhookMapping(String jsonPath, String targetVar) {}
    private record WebhookConfig(String method, String url, Map<String, String> headers, String body, String statusVar, List<WebhookMapping> mappings) {}
    private record Node(String id, boolean isOptions, boolean isOpen, boolean isGenerative, Integer generativeMaxTokens, String generativeLevel, Behavior behavior, String text, Condition condition, Map<String, Object> assignments,
                        Position absolute, List<Edge> children, List<NodeOption> options, WebhookConfig webhook, AgentConfig agent, ReaskConfig reask) {
        List<NodeOption> selectableOptions() {
            if (!isOptions || options.isEmpty()) return List.of();
            return options.stream()
                    .filter(opt -> !isFallbackOnlyOption(opt))
                    .toList();
        }

        private boolean isFallbackOnlyOption(NodeOption opt) {
            if ("fallback".equals(normalizeOptionText(opt.label()))) return true;
            boolean hasFallback = false;
            boolean hasNormal = false;
            for (Edge edge : children) {
                if (opt.id().equals(edge.sourceHandle())) {
                    if (edge.fallback()) hasFallback = true;
                    else hasNormal = true;
                }
            }
            return hasFallback && !hasNormal;
        }

        List<Option> publicOptions() {
            return selectableOptions().stream().map(opt -> new Option(opt.id(), opt.label())).toList();
        }
    }
    private record Draft(String id, String type, Map<?, ?> data, String parent, Position position) {}

    /** Accepts a deserialized schemaVersion=1 canvas. The input is never modified. */
    public static Compilation compile(Map<String, ?> canvas) {
        try {
            return new Compilation(compileChecked(canvas), List.of());
        } catch (Invalid ex) {
            return new Compilation(null, List.of(ex.diagnostic));
        }
    }

    private static Graph compileChecked(Map<String, ?> canvas) {
        if (canvas == null || !(canvas.get("schemaVersion") instanceof Number version)
                || version.doubleValue() != 1.0 || !(canvas.get("nodes") instanceof List<?> sourceNodes)
                || !(canvas.get("edges") instanceof List<?> sourceEdges)) throw invalid("INVALID_CANVAS", null);
        if (sourceNodes.size() > MAX_NODES || sourceEdges.size() > MAX_EDGES) throw invalid("CANVAS_LIMIT_EXCEEDED", null);
        var viewport = object(canvas.get("viewport"), "INVALID_VIEWPORT", null);
        coordinate(viewport.get("x"), null);
        coordinate(viewport.get("y"), null);
        if (!(viewport.get("zoom") instanceof Number zoom) || !Double.isFinite(zoom.doubleValue())
                || zoom.doubleValue() < 0.01 || zoom.doubleValue() > 100) throw invalid("INVALID_VIEWPORT", null);
        if (canvas.containsKey("ibm")) throw invalid("UNSUPPORTED_IBM_CONTENT", null);
        Map<String, Object> initial;
        try { initial = canvas.containsKey("variables") ? immutableJsonMap(normalizeVariableMap(stringMap(canvas.get("variables")))) : Map.of(); }
        catch (IllegalArgumentException ex) { throw invalid("INVALID_CONTEXT", null); }
        var drafts = new LinkedHashMap<String, Draft>();
        for (Object value : sourceNodes) {
            var item = object(value, "INVALID_NODE", null);
            String id = id(item.get("id"), "INVALID_NODE_ID", null);
            String type = item.get("type") instanceof String s ? s : "";
            if (!Set.of("group", "text", "standard", "question", "options", "generative", "webhook", "agent").contains(type)) throw invalid("UNSUPPORTED_NODE_TYPE", id);
            var data = object(item.get("data"), "INVALID_NODE_DATA", id);
            var position = object(item.get("position"), "INVALID_POSITION", id);
            double x = coordinate(position.get("x"), id), y = coordinate(position.get("y"), id);
            String parent = item.get("parentId") == null ? null : id(item.get("parentId"), "INVALID_PARENT", id);
            if (drafts.putIfAbsent(id, new Draft(id, type, data, parent, new Position(x, y))) != null) throw invalid("DUPLICATE_NODE_ID", id);
        }
        var positions = new HashMap<String, Position>();
        for (Draft draft : drafts.values()) absolute(draft, drafts, positions);
        var edges = new HashMap<String, List<Edge>>();
        var edgeIds = new HashSet<String>();
        var fallbacks = new HashSet<String>();
        var pairs = new HashSet<String>();
        var normalTargets = new HashSet<String>();
        var optionTargets = new HashSet<String>();
        var fallbackTargets = new HashSet<String>();
        for (Object value : sourceEdges) {
            var edge = object(value, "INVALID_EDGE", null);
            String edgeId = id(edge.get("id"), "INVALID_EDGE_ID", null);
            if (!edgeIds.add(edgeId)) throw invalid("DUPLICATE_EDGE_ID", edgeId);
            String source = id(edge.get("source"), "INVALID_EDGE_SOURCE", edgeId);
            String target = id(edge.get("target"), "INVALID_EDGE_TARGET", edgeId);
            Draft from = drafts.get(source), to = drafts.get(target);
            if (from == null || to == null) throw invalid("EDGE_NODE_NOT_FOUND", edgeId);
            if ("group".equals(from.type()) || "group".equals(to.type())) throw invalid("GROUP_EXECUTION_EDGE", edgeId);
            String sourceHandle = edge.get("sourceHandle") == null ? null : id(edge.get("sourceHandle"), "INVALID_SOURCE_HANDLE", edgeId);
            validateHandle(from, sourceHandle, edgeId);
            if (edge.get("targetHandle") != null) throw invalid("UNSUPPORTED_TARGET_HANDLE", edgeId);
            boolean fallback = false;
            if (edge.get("data") != null) {
                var data = object(edge.get("data"), "INVALID_EDGE_DATA", edgeId);
                if (data.containsKey("relation")) throw invalid("UNSUPPORTED_EDGE_RELATION", edgeId);
                if (data.containsKey("isFallback")) {
                    if (!(data.get("isFallback") instanceof Boolean b)) throw invalid("INVALID_FALLBACK", edgeId);
                    fallback = b;
                }
            }
            if (fallback && !fallbacks.add(source)) throw invalid("MULTIPLE_FALLBACKS", source);
            String handleKey = sourceHandle == null ? "" : sourceHandle;
            if (!pairs.add(source + "\u0000" + target + "\u0000" + handleKey + "\u0000" + fallback)) throw invalid("DUPLICATE_TRANSITION", edgeId);
            boolean optionBound = !fallback && ("options".equals(from.type()) || "agent".equals(from.type())) && sourceHandle != null && !DEFAULT_HANDLE.equals(sourceHandle);
            if (fallback) fallbackTargets.add(target);
            else if (optionBound) optionTargets.add(target);
            else normalTargets.add(target);
            edges.computeIfAbsent(source, ignored -> new ArrayList<>()).add(new Edge(target, sourceHandle, fallback));
        }
        String start = null;
        var nodes = new LinkedHashMap<String, Node>();
        for (Draft d : drafts.values()) {
            if ("group".equals(d.type())) {
                if (Boolean.TRUE.equals(d.data().get("isStart"))) throw invalid("INVALID_START_NODE", d.id());
                if (Boolean.TRUE.equals(d.data().get("isOpen"))) throw invalid("INVALID_OPEN_NODE", d.id());
                continue;
            }
            if (d.data().containsKey("isStart") && !(d.data().get("isStart") instanceof Boolean)) throw invalid("INVALID_START_NODE", d.id());
            if (Boolean.TRUE.equals(d.data().get("isStart"))) {
                if (start != null) throw invalid("MULTIPLE_START_NODES", d.id());
                start = d.id();
            }
            if (d.data().containsKey("isOpen") && !(d.data().get("isOpen") instanceof Boolean)) throw invalid("INVALID_OPEN_NODE", d.id());
            boolean isOpen = Boolean.TRUE.equals(d.data().get("isOpen"));
            if (d.data().containsKey("generative") && !(d.data().get("generative") instanceof Boolean)) throw invalid("INVALID_GENERATIVE", d.id());
            boolean isGenerative = Boolean.TRUE.equals(d.data().get("generative")) || "generative".equals(d.type());
            Integer generativeMaxTokens = null;
            if (d.data().get("generativeMaxTokens") instanceof Number num) {
                int rawTokens = num.intValue();
                generativeMaxTokens = Math.max(64, Math.min(4096, rawTokens));
            }
            String generativeLevel = null;
            if (d.data().get("generativeLevel") instanceof String lvl) {
                String normalizedLvl = lvl.strip().toLowerCase(Locale.ROOT);
                if (Set.of("precise", "balanced", "creative").contains(normalizedLvl)) {
                    generativeLevel = normalizedLvl;
                }
            }
            if (d.data().containsKey("original") || d.data().containsKey("condition") || d.data().containsKey("conditions")) throw invalid("UNSUPPORTED_NODE_SEMANTICS", d.id());
            List<NodeOption> parsedOptions = parseOutputs(d);
            if (d.data().get("text") != null && !(d.data().get("text") instanceof String)) throw invalid("INVALID_RESPONSE", d.id());
            String text = d.data().get("text") instanceof String s ? s : "";
            if (text.length() > 10000) throw invalid("RESPONSE_TOO_LARGE", d.id());
            var children = new ArrayList<>(edges.getOrDefault(d.id(), List.of()));
            children.sort(Comparator.comparing(Edge::fallback)
                    .thenComparingDouble(e -> positions.get(e.target()).y())
                    .thenComparingDouble(e -> positions.get(e.target()).x())
                    .thenComparing(Edge::target));
            boolean fallbackOnly = fallbackTargets.contains(d.id())
                    && !normalTargets.contains(d.id())
                    && !optionTargets.contains(d.id())
                    && !Boolean.TRUE.equals(d.data().get("isStart"));
            boolean optionOnly = optionTargets.contains(d.id())
                    && !normalTargets.contains(d.id())
                    && !Boolean.TRUE.equals(d.data().get("isStart"));
            Object rawConditionValue = d.data().get("conditionValue");
            boolean noCondition = rawConditionValue == null || (rawConditionValue instanceof String s && s.isBlank());
            Condition condition = fallbackOnly || ((optionOnly || isOpen) && noCondition) ? null : condition(d);
            Behavior behavior = behavior(d);
            WebhookConfig webhook = "webhook".equals(d.type()) ? parseWebhook(d) : null;
            AgentConfig agent = "agent".equals(d.type()) ? parseAgent(d) : null;
            ReaskConfig reask = parseReask(d);
            nodes.put(d.id(), new Node(d.id(), "options".equals(d.type()), isOpen, isGenerative, generativeMaxTokens, generativeLevel, behavior, text, condition, assignments(d), positions.get(d.id()), List.copyOf(children), parsedOptions, webhook, agent, reask));
        }
        if (start == null) throw invalid("START_NODE_REQUIRED", null);
        var openNodes = nodes.values().stream()
                .filter(Node::isOpen)
                .sorted(Comparator.comparingDouble((Node n) -> n.absolute().y())
                        .thenComparingDouble(n -> n.absolute().x())
                        .thenComparing(Node::id))
                .map(Node::id)
                .toList();
        return new Graph(nodes, start, initial, openNodes);
    }

    private static Position absolute(Draft draft, Map<String, Draft> drafts, Map<String, Position> cache) {
        if (cache.containsKey(draft.id())) return cache.get(draft.id());
        var path = new ArrayList<Draft>();
        var seen = new HashSet<String>();
        Draft current = draft;
        while (current != null && !cache.containsKey(current.id())) {
            if (!seen.add(current.id())) throw invalid("PARENT_CYCLE", current.id());
            if (path.size() >= MAX_PARENT_DEPTH) throw invalid("PARENT_DEPTH_EXCEEDED", current.id());
            path.add(current);
            if (current.parent() == null) break;
            var parent = drafts.get(current.parent());
            if (parent == null || !"group".equals(parent.type())) throw invalid("INVALID_PARENT", current.id());
            current = parent;
        }
        Position base = current != null && cache.containsKey(current.id()) ? cache.get(current.id()) : new Position(0, 0);
        for (int i = path.size() - 1; i >= 0; i--) {
            Draft item = path.get(i);
            base = new Position(base.x() + item.position().x(), base.y() + item.position().y());
            if (!Double.isFinite(base.x()) || !Double.isFinite(base.y())) throw invalid("INVALID_POSITION", item.id());
            cache.put(item.id(), base);
        }
        return cache.get(draft.id());
    }

    private static List<NodeOption> parseOutputs(Draft draft) {
        Object raw = draft.data().get("outputs");
        boolean isOptions = "options".equals(draft.type());
        boolean isAgent = "agent".equals(draft.type());
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> outputs) || outputs.size() > 100) throw invalid("INVALID_OUTPUTS", draft.id());
        var ids = new HashSet<String>();
        var parsed = new ArrayList<NodeOption>();
        int index = 0;
        for (Object value : outputs) {
            index++;
            var output = object(value, "INVALID_OUTPUTS", draft.id());
            String outputId = id(output.get("id"), "INVALID_OUTPUTS", draft.id());
            if (!ids.add(outputId)) throw invalid("DUPLICATE_OUTPUT_ID", draft.id());
            Object responseObj = isAgent ? output.get("description") : output.get("response");
            String response = "";
            if (responseObj != null) {
                if (!(responseObj instanceof String s)) throw invalid("INVALID_OUTPUTS", draft.id());
                if (!isOptions && !isAgent && !s.isEmpty()) throw invalid("UNSUPPORTED_OUTPUT_RESPONSE", draft.id());
                if (s.length() > 10000) throw invalid("RESPONSE_TOO_LARGE", draft.id());
                response = s.strip();
            }
            if (isOptions || isAgent) {
                Object nameObj = output.get("name") != null ? output.get("name") : output.get("label");
                if (nameObj != null && !(nameObj instanceof String)) throw invalid("INVALID_OUTPUTS", draft.id());
                String label = nameObj instanceof String s && !s.isBlank() ? s.strip() : (isAgent ? "Saída " + index : "Opção " + index);
                parsed.add(new NodeOption(outputId, label, response));
            }
        }
        return List.copyOf(parsed);
    }

    private static void validateHandle(Draft from, Object value, String edgeId) {
        if (value == null) return;
        String handle = id(value, "INVALID_SOURCE_HANDLE", edgeId);
        Object raw = from.data().get("outputs");
        if (raw == null || raw instanceof List<?> list && list.isEmpty()) {
            if (!DEFAULT_HANDLE.equals(handle)) throw invalid("SOURCE_HANDLE_NOT_FOUND", edgeId);
            return;
        }
        if (!(raw instanceof List<?> outputs)) throw invalid("INVALID_OUTPUTS", from.id());
        for (Object output : outputs) {
            var item = object(output, "INVALID_OUTPUTS", from.id());
            if (handle.equals(item.get("id"))) return;
        }
        throw invalid("SOURCE_HANDLE_NOT_FOUND", edgeId);
    }

    private static ReaskConfig parseReask(Draft d) {
        Object rawMsg = d.data().get("reaskMessage");
        if (!(rawMsg instanceof String msg) || msg.isBlank()) return null;
        String trimmed = msg.strip();
        if (trimmed.length() > 4000) trimmed = trimmed.substring(0, 4000);
        int maxRetries = 2;
        Object rawRetries = d.data().get("reaskMaxRetries");
        if (rawRetries instanceof Number n) {
            maxRetries = Math.max(1, Math.min(5, n.intValue()));
        }
        return new ReaskConfig(trimmed, maxRetries);
    }

    private static Behavior behavior(Draft d) {
        if ("options".equals(d.type()) || "agent".equals(d.type())) {
            if (d.data().containsKey("waitForUserInput") && !(d.data().get("waitForUserInput") instanceof Boolean)) {
                throw invalid("INVALID_WAIT_BEHAVIOR", d.id());
            }
            return Behavior.WAIT;
        }
        if (d.data().containsKey("waitForUserInput")) {
            if (!(d.data().get("waitForUserInput") instanceof Boolean wait)) {
                throw invalid("INVALID_WAIT_BEHAVIOR", d.id());
            }
            return wait ? Behavior.WAIT : Behavior.ADVANCE;
        }
        return "question".equals(d.type()) ? Behavior.WAIT : Behavior.ADVANCE;
    }

    private static Condition condition(Draft d) {
        Object rawType = d.data().get("conditionType");
        if (rawType != null && !(rawType instanceof String)) throw invalid("UNSUPPORTED_CONDITION", d.id());
        if (!(d.data().get("conditionValue") instanceof String raw) || raw.isBlank()) {
            throw invalid("CONDITION_REQUIRED", d.id());
        }
        String type = rawType instanceof String s && !s.isBlank() ? s : "intent";
        String value = raw.strip();
        return switch (type) {
            case "boolean" -> {
                if (!Set.of("true", "false").contains(value)) throw invalid("INVALID_BOOLEAN_CONDITION", d.id());
                yield new Condition(ConditionKind.BOOLEAN, value, null);
            }
            case "intent", "entity" -> {
                if (!NAME.matcher(value).matches()) throw invalid("INVALID_CONDITION_IDENTIFIER", d.id());
                yield new Condition("intent".equals(type) ? ConditionKind.INTENT : ConditionKind.ENTITY, value, null);
            }
            case "validation" -> parseCompoundCondition(value, d.id(), 0);
            default -> throw invalid("UNSUPPORTED_CONDITION", d.id());
        };
    }

    private static final int MAX_CONDITION_LENGTH = 1000;
    private static final int MAX_CONDITION_DEPTH = 16;

    private static Condition parseCompoundCondition(String raw, String nodeId, int depth) {
        if (depth > MAX_CONDITION_DEPTH || raw == null || raw.length() > MAX_CONDITION_LENGTH) {
            throw invalid("UNSUPPORTED_CONDITION", nodeId);
        }
        String trimmed = stripOuterParens(raw.strip());
        if (trimmed.isEmpty()) throw invalid("UNSUPPORTED_CONDITION", nodeId);
        List<String> orParts = splitTopLevel(trimmed, "||");
        if (orParts.size() > 1) {
            var list = new ArrayList<Condition>(orParts.size());
            for (String part : orParts) list.add(parseCompoundCondition(part, nodeId, depth + 1));
            return Condition.composite(ConditionKind.OR, list);
        }
        List<String> andParts = splitTopLevel(trimmed, "&&");
        if (andParts.size() > 1) {
            var list = new ArrayList<Condition>(andParts.size());
            for (String part : andParts) list.add(parseCompoundCondition(part, nodeId, depth + 1));
            return Condition.composite(ConditionKind.AND, list);
        }
        if (trimmed.startsWith("!") && !trimmed.startsWith("!=")) {
            String inner = trimmed.substring(1).strip();
            if (inner.startsWith("(") || inner.startsWith("#") || inner.startsWith("@") || inner.startsWith("!")) {
                return Condition.composite(ConditionKind.NOT, List.of(parseCompoundCondition(inner, nodeId, depth + 1)));
            }
        }
        if (trimmed.startsWith("#")) {
            String name = trimmed.substring(1).strip();
            if (!NAME.matcher(name).matches()) throw invalid("INVALID_CONDITION_IDENTIFIER", nodeId);
            return new Condition(ConditionKind.INTENT, name, null);
        }
        if (trimmed.startsWith("@")) {
            String name = trimmed.substring(1).strip();
            if (!NAME.matcher(name).matches()) throw invalid("INVALID_CONDITION_IDENTIFIER", nodeId);
            return new Condition(ConditionKind.ENTITY, name, null);
        }
        if ("true".equals(trimmed) || "false".equals(trimmed)) {
            return new Condition(ConditionKind.BOOLEAN, trimmed, null);
        }
        var comparison = COMPARISON.matcher(trimmed);
        if (comparison.matches()) {
            String lhs = comparison.group(1);
            CompareOp op = switch (comparison.group(2)) {
                case "==" -> CompareOp.EQ;
                case "!=" -> CompareOp.NE;
                case ">" -> CompareOp.GT;
                case ">=" -> CompareOp.GE;
                case "<" -> CompareOp.LT;
                case "<=" -> CompareOp.LE;
                default -> throw invalid("UNSUPPORTED_CONDITION", nodeId);
            };
            if (comparison.group(3) != null || comparison.group(4) != null) {
                if (op != CompareOp.EQ && op != CompareOp.NE) throw invalid("UNSUPPORTED_CONDITION", nodeId);
                String literal = comparison.group(3) != null ? comparison.group(3) : comparison.group(4);
                return new Condition(ConditionKind.COMPARE, lhs, op, RhsKind.STRING, literal);
            }
            if (comparison.group(5) != null) {
                return new Condition(ConditionKind.COMPARE, lhs, op, RhsKind.VARIABLE, comparison.group(5));
            }
            if (comparison.group(6) != null) {
                if (op != CompareOp.EQ && op != CompareOp.NE) throw invalid("UNSUPPORTED_CONDITION", nodeId);
                return new Condition(ConditionKind.COMPARE, lhs, op, RhsKind.BOOLEAN, comparison.group(6));
            }
            if (comparison.group(7) != null) {
                return new Condition(ConditionKind.COMPARE, lhs, op, RhsKind.NUMBER, comparison.group(7));
            }
            throw invalid("UNSUPPORTED_CONDITION", nodeId);
        }
        var reference = REFERENCE.matcher(trimmed);
        if (reference.matches()) {
            return new Condition(reference.group(1) != null ? ConditionKind.NOT_REFERENCE : ConditionKind.REFERENCE, reference.group(2), null);
        }
        throw invalid("UNSUPPORTED_CONDITION", nodeId);
    }

    private static String stripOuterParens(String expr) {
        String s = expr;
        while (s.startsWith("(") && s.endsWith(")")) {
            int depth = 0;
            char quote = 0;
            boolean wrapsWhole = true;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (quote != 0) {
                    if (c == '\\' && i + 1 < s.length()) { i++; continue; }
                    if (c == quote) quote = 0;
                    continue;
                }
                if (c == '"' || c == '\'') { quote = c; continue; }
                if (c == '(') depth++;
                else if (c == ')') {
                    depth--;
                    if (depth == 0 && i < s.length() - 1) { wrapsWhole = false; break; }
                }
            }
            if (!wrapsWhole || depth != 0) break;
            s = s.substring(1, s.length() - 1).strip();
        }
        return s;
    }

    private static List<String> splitTopLevel(String expr, String op) {
        var parts = new ArrayList<String>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        int opLen = op.length();
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < expr.length()) { i++; continue; }
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') { quote = c; continue; }
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (depth == 0 && expr.startsWith(op, i)) {
                parts.add(expr.substring(start, i));
                i += opLen - 1;
                start = i + 1;
            }
        }
        parts.add(expr.substring(start));
        return parts;
    }

    private static Map<String, Object> assignments(Draft d) {
        Object value = d.data().get("variables");
        if (value == null) return Map.of();
        if (!(value instanceof List<?> list)) throw invalid("UNSUPPORTED_VARIABLES", d.id());
        var result = new LinkedHashMap<String, Object>();
        for (Object item : list) {
            var variable = object(item, "INVALID_VARIABLE", d.id());
            Object scope = variable.get("scope");
            if (scope != null && !"context".equals(scope) && !"node".equals(scope)) {
                throw invalid("UNSUPPORTED_VARIABLE_SCOPE", d.id());
            }
            if (!(variable.get("name") instanceof String rawName) || !(variable.get("value") instanceof String text)) {
                throw invalid("INVALID_VARIABLE", d.id());
            }
            String name = normalizeVarName(rawName);
            if (name == null) throw invalid("INVALID_VARIABLE", d.id());
            if (result.containsKey(name)) throw invalid("DUPLICATE_VARIABLE", d.id());
            result.put(name, text);
        }
        return Collections.unmodifiableMap(result);
    }

    private static String normalizeVarName(String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (!trimmed.startsWith("$")) return null;
        String name = trimmed.substring(1);
        return NAME.matcher(name).matches() ? name : null;
    }

    private static Map<String, Object> normalizeVariableMap(Map<String, Object> raw) {
        var normalized = new LinkedHashMap<String, Object>();
        for (var entry : raw.entrySet()) {
            String key = entry.getKey().strip();
            if (key.startsWith("$")) key = key.substring(1);
            if (key.isEmpty()) throw new IllegalArgumentException("Invalid variable key");
            normalized.put(key, entry.getValue());
        }
        return normalized;
    }

    private static WebhookConfig parseWebhook(Draft d) {
        Object raw = d.data().get("webhook");
        if (raw == null) throw invalid("INVALID_WEBHOOK", d.id());
        var cfg = object(raw, "INVALID_WEBHOOK", d.id());
        String method = cfg.get("method") instanceof String s && !s.isBlank() ? s.strip().toUpperCase(Locale.ROOT) : "GET";
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method)) throw invalid("INVALID_WEBHOOK", d.id());
        if (!(cfg.get("url") instanceof String url) || url.isBlank() || url.length() > 2000) throw invalid("INVALID_WEBHOOK", d.id());
        var headers = new LinkedHashMap<String, String>();
        if (cfg.get("headers") instanceof List<?> list) {
            if (list.size() > 30) throw invalid("INVALID_WEBHOOK", d.id());
            for (Object item : list) {
                var h = object(item, "INVALID_WEBHOOK", d.id());
                if (h.get("key") instanceof String k && !k.isBlank() && h.get("value") instanceof String v) {
                    headers.put(k.strip(), v);
                }
            }
        }
        String body = cfg.get("body") instanceof String b ? b : "";
        if (body.length() > 20000) throw invalid("INVALID_WEBHOOK", d.id());
        String statusVar = null;
        if (cfg.get("statusVar") instanceof String sv && !sv.isBlank()) {
            String clean = sv.strip();
            if (clean.startsWith("$")) clean = clean.substring(1);
            if (!NAME.matcher(clean).matches()) throw invalid("INVALID_WEBHOOK", d.id());
            statusVar = clean;
        }
        var mappings = new ArrayList<WebhookMapping>();
        if (cfg.get("responseMappings") instanceof List<?> list) {
            if (list.size() > 50) throw invalid("INVALID_WEBHOOK", d.id());
            for (Object item : list) {
                var m = object(item, "INVALID_WEBHOOK", d.id());
                if (m.get("jsonPath") instanceof String path && !path.isBlank() && m.get("targetVar") instanceof String tv && !tv.isBlank()) {
                    String clean = tv.strip();
                    if (clean.startsWith("$")) clean = clean.substring(1);
                    if (!NAME.matcher(clean).matches()) throw invalid("INVALID_WEBHOOK", d.id());
                    mappings.add(new WebhookMapping(path.strip(), clean));
                }
            }
        }
        return new WebhookConfig(method, url.strip(), Collections.unmodifiableMap(headers), body, statusVar, List.copyOf(mappings));
    }

    private static AgentConfig parseAgent(Draft d) {
        Object raw = d.data().get("agent");
        var cfg = raw == null ? Map.<String, Object>of() : object(raw, "INVALID_AGENT", d.id());
        String objective = cfg.get("objective") instanceof String s ? s.strip() : "";
        if (objective.isEmpty() && d.data().get("text") instanceof String fallbackText) {
            objective = fallbackText.strip();
        }
        if (objective.length() > 4000) throw invalid("INVALID_AGENT", d.id());
        String greeting = cfg.get("greeting") instanceof String s ? s.strip() : "";
        if (greeting.length() > 2000) throw invalid("INVALID_AGENT", d.id());
        int maxTurns = 5;
        if (cfg.get("maxTurns") instanceof Number n) {
            maxTurns = Math.max(1, Math.min(15, n.intValue()));
        }
        boolean useKnowledge = !(cfg.get("useKnowledge") instanceof Boolean b) || b;
        var captureVars = new ArrayList<String>();
        if (cfg.get("captureVars") instanceof List<?> list) {
            if (list.size() > 30) throw invalid("INVALID_AGENT", d.id());
            for (Object item : list) {
                if (item instanceof String rawVar && !rawVar.isBlank()) {
                    String clean = rawVar.strip();
                    if (clean.startsWith("$")) clean = clean.substring(1);
                    if (NAME.matcher(clean).matches() && !captureVars.contains(clean)) {
                        captureVars.add(clean);
                    }
                }
            }
        }
        String level = null;
        if (cfg.get("level") instanceof String lvl) {
            String normalized = lvl.strip().toLowerCase(Locale.ROOT);
            if (Set.of("precise", "balanced", "creative").contains(normalized)) level = normalized;
        }
        Integer maxTokens = null;
        if (cfg.get("maxTokens") instanceof Number n) {
            maxTokens = Math.max(64, Math.min(4096, n.intValue()));
        }
        return new AgentConfig(objective, greeting, maxTurns, useKnowledge, List.copyOf(captureVars), level, maxTokens);
    }

    /** Initializes execution. The start condition is evaluated with no recognized intent/entity. */
    public static Result start(Graph graph, Map<String, Object> context) {
        return start(graph, context, null);
    }

    public static Result start(Graph graph, Map<String, Object> context, WebhookExecutor webhookExecutor) {
        Objects.requireNonNull(graph);
        var merged = new LinkedHashMap<String, Object>(graph.initialContext);
        try {
            merged.putAll(immutableJsonMap(normalizeVariableMap(context == null ? Map.of() : new LinkedHashMap<>(context))));
        } catch (IllegalArgumentException ex) {
            return failure(new State(null, Mode.DIAGNOSTIC, Map.of()), "INVALID_CONTEXT", null, List.of(), List.of());
        }
        var state = new State(null, Mode.WAITING, merged);
        Node first = graph.nodes.get(graph.start);
        if (!matches(first.condition(), Input.empty(), state.context())) return failure(state, "START_CONDITION_NOT_MET", first.id(), List.of(), List.of());
        return run(graph, state, first.id(), Input.empty(), List.of(), webhookExecutor);
    }

    /** Processes one new input only when the previous state is waiting. */
    public static Result resume(Graph graph, State state, Input input) {
        return resume(graph, state, input, null);
    }

    public static Result resume(Graph graph, State state, Input input, WebhookExecutor webhookExecutor) {
        Objects.requireNonNull(graph);
        Objects.requireNonNull(state);
        Objects.requireNonNull(input);
        if (state.mode() != Mode.WAITING || state.currentNodeId() == null || !graph.nodes.containsKey(state.currentNodeId())
                || graph.nodes.get(state.currentNodeId()).behavior() != Behavior.WAIT) {
            return failure(state, "INVALID_RUNTIME_STATE", state.currentNodeId(), List.of(), List.of());
        }
        var baseContext = new LinkedHashMap<>(state.context());
        if (input.text() != null) baseContext.put("input", input.text());
        if (!input.entityValues().isEmpty()) baseContext.putAll(input.entityValues());
        Node current = graph.nodes.get(state.currentNodeId());
        if (current.isOptions()) {
            NodeOption chosen = matchOption(current.selectableOptions(), input.text());
            if (chosen != null) {
                baseContext.remove("__reask_count");
                var workingState = new State(state.currentNodeId(), state.mode(), baseContext);
                var prefixOutputs = new ArrayList<Output>();
                if (!chosen.response().isEmpty()) {
                    prefixOutputs.add(new Output(current.id(), interpolate(chosen.response(), workingState.context(), input.entityValues())));
                }
                String next = chooseForOption(current, chosen.id(), graph, input, workingState.context());
                if (next == null) {
                    return new Result(new State(current.id(), Mode.FINISHED, workingState.context()), prefixOutputs, List.of(), List.of(), List.of());
                }
                return run(graph, workingState, next, input, prefixOutputs, webhookExecutor);
            }
            String directNext = chooseDirectOrConditionalOpen(current, graph, input, baseContext, true);
            if (directNext != null) {
                baseContext.remove("__reask_count");
                return run(graph, new State(state.currentNodeId(), state.mode(), baseContext), directNext, input, List.of(), webhookExecutor);
            }
            Result reaskResult = tryReask(current, baseContext, input);
            if (reaskResult != null) return reaskResult;
            baseContext.remove("__reask_count");
            var workingState = new State(state.currentNodeId(), state.mode(), baseContext);
            String fallbackNext = chooseFallbackOrGlobalOpen(current, graph);
            if (fallbackNext != null) return run(graph, workingState, fallbackNext, input, List.of(), webhookExecutor);
            if (current.children().isEmpty()) return new Result(new State(current.id(), Mode.FINISHED, workingState.context()), List.of(), List.of(), List.of());
            return failure(workingState, "NO_MATCHING_TRANSITION", current.id(), List.of(), List.of());
        }
        String directNext = chooseDirectOrConditionalOpen(current, graph, input, baseContext, false);
        if (directNext != null) {
            baseContext.remove("__reask_count");
            return run(graph, new State(state.currentNodeId(), state.mode(), baseContext), directNext, input, List.of(), webhookExecutor);
        }
        Result reaskResult = tryReask(current, baseContext, input);
        if (reaskResult != null) return reaskResult;
        baseContext.remove("__reask_count");
        var workingState = new State(state.currentNodeId(), state.mode(), baseContext);
        String fallbackNext = chooseFallbackOrGlobalOpen(current, graph);
        if (fallbackNext != null) return run(graph, workingState, fallbackNext, input, List.of(), webhookExecutor);
        if (current.children().isEmpty()) return new Result(new State(current.id(), Mode.FINISHED, workingState.context()), List.of(), List.of(), List.of());
        return failure(workingState, "NO_MATCHING_TRANSITION", current.id(), List.of(), List.of());
    }

    private static Result tryReask(Node current, Map<String, Object> context, Input input) {
        if (current.reask() == null) return null;
        int attempts = context.get("__reask_count") instanceof Number n ? n.intValue() : 0;
        if (attempts >= current.reask().maxRetries()) return null;
        context.put("__reask_count", attempts + 1);
        var reaskOutput = new Output(current.id(), interpolate(current.reask().message(), context, input.entityValues()), false);
        return new Result(new State(current.id(), Mode.WAITING, context), List.of(reaskOutput), List.of(current.id()), List.of(), current.publicOptions());
    }

    public static Result advanceFromAgent(Graph graph, State state, String chosenExitId, String agentReply,
                                          Map<String, Object> capturedVars, Input input, WebhookExecutor webhookExecutor) {
        Objects.requireNonNull(graph);
        Objects.requireNonNull(state);
        Node current = graph.nodes.get(state.currentNodeId());
        if (current == null || current.agent() == null) {
            return failure(state, "INVALID_RUNTIME_STATE", state.currentNodeId(), List.of(), List.of());
        }
        var nextContext = new LinkedHashMap<>(state.context());
        nextContext.remove("__agent_turns");
        nextContext.remove("__agent_history");
        if (capturedVars != null) {
            nextContext.putAll(capturedVars);
        }
        var prefix = new ArrayList<Output>();
        if (agentReply != null && !agentReply.isBlank()) {
            prefix.add(new Output(current.id(), agentReply.strip(), false));
        }
        var working = new State(current.id(), Mode.WAITING, nextContext);
        Input effectiveInput = input == null ? Input.empty() : input;
        String next = chosenExitId != null ? chooseForOption(current, chosenExitId, graph, effectiveInput, nextContext) : null;
        if (next == null) {
            next = chooseWithOpenNodes(current, graph, effectiveInput, nextContext, true);
        }
        if (next == null) {
            return new Result(new State(current.id(), Mode.FINISHED, nextContext), prefix, List.of(), List.of(), List.of());
        }
        return run(graph, working, next, effectiveInput, prefix, webhookExecutor);
    }

    private static Result run(Graph graph, State original, String first, Input input, List<Output> initialOutputs, WebhookExecutor webhookExecutor) {
        var context = new LinkedHashMap<>(original.context());
        var outputs = new ArrayList<Output>(initialOutputs);
        var visited = new ArrayList<String>();
        String id = first;
        int webhookCount = 0;
        for (int step = 0; step < MAX_STEPS; step++) {
            Node node = graph.nodes.get(id);
            visited.add(id);
            for (var entry : node.assignments().entrySet()) {
                context.put(entry.getKey(), resolveAssignment(entry.getValue(), context, input.entityValues()));
            }
            if (node.webhook() != null) {
                if (++webhookCount > MAX_WEBHOOKS_PER_TURN) {
                    return failure(new State(id, Mode.DIAGNOSTIC, context), "WEBHOOK_LIMIT_EXCEEDED", id, outputs, visited);
                }
                executeWebhook(node.webhook(), context, input.entityValues(), webhookExecutor);
            }
            if (node.agent() != null) {
                context.put("__agent_turns", 0);
                context.remove("__agent_history");
                if (!node.agent().greeting().isEmpty()) {
                    outputs.add(new Output(id, interpolate(node.agent().greeting(), context, input.entityValues()), false));
                } else if (!node.agent().objective().isEmpty()) {
                    outputs.add(new Output(id, interpolate(node.agent().objective(), context, input.entityValues()), true, node.agent().maxTokens(), node.agent().level()));
                }
                return new Result(new State(id, Mode.WAITING, context), outputs, visited, List.of(), List.of());
            }
            if (!node.text().isEmpty()) outputs.add(new Output(id, interpolate(node.text(), context, input.entityValues()), node.isGenerative(), node.generativeMaxTokens(), node.generativeLevel()));
            if (node.behavior() == Behavior.WAIT) return new Result(new State(id, Mode.WAITING, context), outputs, visited, List.of(), node.publicOptions());
            if (node.children().isEmpty()) return new Result(new State(id, Mode.FINISHED, context), outputs, visited, List.of(), List.of());
            String next = choose(node, graph, input, context);
            if (next == null) return failure(new State(id, Mode.DIAGNOSTIC, context), "NO_MATCHING_TRANSITION", id, outputs, visited);
            id = next;
        }
        return failure(new State(id, Mode.DIAGNOSTIC, context), "STEP_LIMIT_EXCEEDED", id, outputs, visited);
    }

    private static void executeWebhook(WebhookConfig config, Map<String, Object> context, Map<String, String> entityValues, WebhookExecutor executor) {
        if (executor == null) {
            if (config.statusVar() != null) context.put(config.statusVar(), 0);
            return;
        }
        String resolvedUrl = stripControlChars(interpolate(config.url(), context, entityValues));
        var resolvedHeaders = new LinkedHashMap<String, String>();
        for (var h : config.headers().entrySet()) {
            resolvedHeaders.put(stripControlChars(h.getKey()), stripControlChars(interpolate(h.getValue(), context, entityValues)));
        }
        String trimmedBody = config.body().strip();
        boolean jsonBody = trimmedBody.startsWith("{") || trimmedBody.startsWith("[");
        String resolvedBody = config.body().isEmpty() ? ""
                : (jsonBody ? interpolateJson(config.body(), context, entityValues) : interpolate(config.body(), context, entityValues));
        WebhookExecutor.Response resp = executor.execute(new WebhookExecutor.Request(config.method(), resolvedUrl, resolvedHeaders, resolvedBody));
        if (config.statusVar() != null) {
            context.put(config.statusVar(), resp.statusCode());
        }
        if (resp.body() == null || resp.body().isBlank() || config.mappings().isEmpty()) return;
        try {
            JsonNode root = WEBHOOK_JSON.readTree(resp.body());
            for (WebhookMapping mapping : config.mappings()) {
                Object extracted = extractJsonPath(root, mapping.jsonPath());
                if (extracted != null) {
                    context.put(mapping.targetVar(), extracted);
                }
            }
        } catch (Exception ignored) {
            // Resposta não é JSON válido; statusCode já foi gravado em statusVar.
        }
    }

    private static Object extractJsonPath(JsonNode root, String path) {
        JsonNode current = root;
        for (String segment : path.split("\\.")) {
            if (current == null || current.isNull() || current.isMissingNode()) return null;
            String key = segment.strip();
            if (key.isEmpty()) continue;
            if (current.isArray()) {
                try {
                    int idx = Integer.parseInt(key);
                    current = current.get(idx);
                } catch (NumberFormatException ex) {
                    return null;
                }
            } else {
                current = current.get(key);
            }
        }
        if (current == null || current.isNull() || current.isMissingNode()) return null;
        if (current.isTextual()) return current.asString();
        if (current.isBoolean()) return current.asBoolean();
        if (current.isIntegralNumber()) return current.asLong();
        if (current.isFloatingPointNumber()) return current.asDouble();
        return current.toString();
    }

    private static Object resolveAssignment(Object value, Map<String, Object> context, Map<String, String> entityValues) {
        if (!(value instanceof String text)) return value;
        String trimmed = text.strip();
        var singleRef = REFERENCE.matcher(trimmed);
        if (singleRef.matches() && singleRef.group(1) == null) {
            String refName = singleRef.group(2);
            if (context.containsKey(refName)) return context.get(refName);
        }
        var entityRef = ENTITY_TOKEN.matcher(trimmed);
        if (entityRef.matches()) {
            String key = entityRef.group(1);
            if (entityValues.containsKey(key)) return entityValues.get(key);
            if (context.containsKey(key)) return context.get(key);
        }
        var evaluated = ExpressionEvaluator.tryEvaluate(trimmed, context, entityValues);
        if (evaluated.isPresent()) return evaluated.get();
        return interpolate(text, context, entityValues);
    }

    private static String stripControlChars(String text) {
        if (text == null) return "";
        return text.replace("\r", "").replace("\n", "").replace("\0", "");
    }

    private static String escapeJsonString(String value) {
        if (value == null) return "";
        var sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static String interpolateJson(String text, Map<String, Object> context, Map<String, String> entityValues) {
        if (text == null || (text.indexOf('$') < 0 && text.indexOf('@') < 0)) return text;
        String result = text;
        if (result.indexOf('$') >= 0 && !context.isEmpty()) {
            Matcher matcher = VAR_TOKEN.matcher(result);
            var sb = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (context.containsKey(key)) {
                    Object val = context.get(key);
                    String safe = val == null ? "" : escapeJsonString(String.valueOf(val));
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(safe));
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            result = sb.toString();
        }
        if (result.indexOf('@') >= 0 && (!entityValues.isEmpty() || !context.isEmpty())) {
            Matcher matcher = ENTITY_TOKEN.matcher(result);
            var sb = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (entityValues.containsKey(key)) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(escapeJsonString(entityValues.get(key))));
                } else if (context.containsKey(key)) {
                    Object val = context.get(key);
                    String safe = val == null ? "" : escapeJsonString(String.valueOf(val));
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(safe));
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            result = sb.toString();
        }
        return result;
    }

    private static String interpolate(String text, Map<String, Object> context, Map<String, String> entityValues) {
        if (text == null || (text.indexOf('$') < 0 && text.indexOf('@') < 0)) return text;
        String result = text;
        if (result.indexOf('$') >= 0 && !context.isEmpty()) {
            Matcher matcher = VAR_TOKEN.matcher(result);
            var sb = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (context.containsKey(key)) {
                    Object val = context.get(key);
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            result = sb.toString();
        }
        if (result.indexOf('@') >= 0 && (!entityValues.isEmpty() || !context.isEmpty())) {
            Matcher matcher = ENTITY_TOKEN.matcher(result);
            var sb = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (entityValues.containsKey(key)) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(entityValues.get(key)));
                } else if (context.containsKey(key)) {
                    Object val = context.get(key);
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            result = sb.toString();
        }
        return result;
    }

    private static NodeOption matchOption(List<NodeOption> options, String rawText) {
        if (options.isEmpty() || rawText == null || rawText.isBlank()) return null;
        String trimmed = rawText.strip();
        for (NodeOption option : options) {
            if (option.id().equals(trimmed)) return option;
        }
        String normalized = normalizeOptionText(trimmed);
        if (!normalized.isEmpty()) {
            for (NodeOption option : options) {
                if (normalizeOptionText(option.label()).equals(normalized)) return option;
            }
        }
        try {
            int idx = Integer.parseInt(trimmed);
            if (idx >= 1 && idx <= options.size()) return options.get(idx - 1);
        } catch (NumberFormatException ignored) {}
        return null;
    }

    private static String normalizeOptionText(String value) {
        String decomposed = Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{M}+", "").replaceAll("[^a-z0-9]+", " ").strip();
    }

    private static String chooseForOption(Node parent, String optionId, Graph graph, Input input, Map<String, Object> context) {
        String directTarget = null;
        for (Edge edge : parent.children()) {
            if (edge.fallback() || !optionId.equals(edge.sourceHandle())) continue;
            Condition cond = graph.nodes.get(edge.target()).condition();
            if (cond == null || matches(cond, input, context)) return edge.target();
            if (directTarget == null && !(cond.kind() == ConditionKind.BOOLEAN && "false".equals(cond.name()))) {
                directTarget = edge.target();
            }
        }
        return directTarget;
    }

    private static String chooseDirectOrConditionalOpen(Node parent, Graph graph, Input input, Map<String, Object> context, boolean skipOptionBooleanEdges) {
        var optionIds = skipOptionBooleanEdges ? new HashSet<String>() : Set.<String>of();
        if (skipOptionBooleanEdges) {
            for (NodeOption opt : parent.options()) optionIds.add(opt.id());
        }
        for (Edge edge : parent.children()) {
            if (edge.fallback()) continue;
            Condition cond = graph.nodes.get(edge.target()).condition();
            if (cond == null) continue;
            if (skipOptionBooleanEdges && edge.sourceHandle() != null && optionIds.contains(edge.sourceHandle()) && cond.kind() == ConditionKind.BOOLEAN) {
                continue;
            }
            if (matches(cond, input, context)) return edge.target();
        }
        for (String openId : graph.openNodes) {
            if (openId.equals(parent.id())) continue;
            Node openNode = graph.nodes.get(openId);
            if (openNode.condition() != null && matches(openNode.condition(), input, context)) {
                return openId;
            }
        }
        return null;
    }

    private static String chooseFallbackOrGlobalOpen(Node parent, Graph graph) {
        for (Edge edge : parent.children()) {
            if (edge.fallback()) return edge.target();
        }
        for (String openId : graph.openNodes) {
            if (openId.equals(parent.id())) continue;
            if (graph.nodes.get(openId).condition() == null) return openId;
        }
        return null;
    }

    private static String chooseWithOpenNodes(Node parent, Graph graph, Input input, Map<String, Object> context, boolean skipOptionBooleanEdges) {
        String direct = chooseDirectOrConditionalOpen(parent, graph, input, context, skipOptionBooleanEdges);
        return direct != null ? direct : chooseFallbackOrGlobalOpen(parent, graph);
    }

    private static String choose(Node parent, Graph graph, Input input, Map<String, Object> context) {
        String fallback = null;
        for (Edge edge : parent.children()) {
            if (edge.fallback()) fallback = edge.target();
            else if (matches(graph.nodes.get(edge.target()).condition(), input, context)) return edge.target();
        }
        return fallback;
    }

    private static boolean matches(Condition condition, Input input, Map<String, Object> context) {
        return switch (condition.kind()) {
            case BOOLEAN -> "true".equals(condition.name());
            case INTENT -> condition.name().equals(input.intent());
            case ENTITY -> input.entities().contains(condition.name());
            case REFERENCE -> isTruthy(context.get(condition.name()));
            case NOT_REFERENCE -> !isTruthy(context.get(condition.name()));
            case COMPARE -> compare(context.get(condition.name()), condition, context);
            case AND -> condition.children().stream().allMatch(c -> matches(c, input, context));
            case OR -> condition.children().stream().anyMatch(c -> matches(c, input, context));
            case NOT -> !matches(condition.children().getFirst(), input, context);
        };
    }

    private static boolean isTruthy(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return toBigDecimal(n).compareTo(BigDecimal.ZERO) != 0;
        if (value instanceof String s) return !s.isEmpty() && !"false".equalsIgnoreCase(s.strip());
        return true;
    }

    private static boolean compare(Object left, Condition condition, Map<String, Object> context) {
        CompareOp op = condition.op();
        return switch (condition.rhsKind()) {
            case STRING -> {
                if (!(left instanceof String s)) yield false;
                yield op == CompareOp.EQ ? s.equals(condition.expected()) : !s.equals(condition.expected());
            }
            case BOOLEAN -> {
                Boolean lb = toBoolean(left);
                if (lb == null) yield false;
                boolean rb = Boolean.parseBoolean(condition.expected());
                yield op == CompareOp.EQ ? lb == rb : lb != rb;
            }
            case NUMBER -> {
                BigDecimal ln = toNumber(left);
                if (ln == null) yield false;
                yield compareDecimals(ln, new BigDecimal(condition.expected()), op);
            }
            case VARIABLE -> {
                Object right = context.get(condition.expected());
                if (left == null || right == null) yield false;
                if (op == CompareOp.EQ || op == CompareOp.NE) {
                    boolean eq = valuesEqual(left, right);
                    yield op == CompareOp.EQ ? eq : !eq;
                }
                BigDecimal ln = toNumber(left);
                BigDecimal rn = toNumber(right);
                yield ln != null && rn != null && compareDecimals(ln, rn, op);
            }
        };
    }

    private static boolean valuesEqual(Object left, Object right) {
        if (left == null || right == null) return left == right;
        BigDecimal ln = toNumber(left);
        BigDecimal rn = toNumber(right);
        if (ln != null && rn != null) return ln.compareTo(rn) == 0;
        Boolean lb = toBoolean(left);
        Boolean rb = toBoolean(right);
        if (lb != null && rb != null) return lb.equals(rb);
        return String.valueOf(left).equals(String.valueOf(right));
    }

    private static boolean compareDecimals(BigDecimal left, BigDecimal right, CompareOp op) {
        int cmp = left.compareTo(right);
        return switch (op) {
            case EQ -> cmp == 0;
            case NE -> cmp != 0;
            case GT -> cmp > 0;
            case GE -> cmp >= 0;
            case LT -> cmp < 0;
            case LE -> cmp <= 0;
        };
    }

    private static Boolean toBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            String trimmed = s.strip().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed)) return Boolean.TRUE;
            if ("false".equals(trimmed)) return Boolean.FALSE;
        }
        return null;
    }

    private static BigDecimal toNumber(Object value) {
        if (value instanceof Number n) return toBigDecimal(n);
        if (value instanceof String s) {
            String trimmed = s.strip();
            if (trimmed.isEmpty()) return null;
            try { return new BigDecimal(trimmed); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static BigDecimal toBigDecimal(Number n) {
        if (n instanceof BigDecimal bd) return bd;
        if (n instanceof java.math.BigInteger bi) return new BigDecimal(bi);
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) return BigDecimal.valueOf(n.longValue());
        return BigDecimal.valueOf(n.doubleValue());
    }

    private static Result failure(State state, String code, String id, List<Output> outputs, List<String> visited) {
        return new Result(new State(state.currentNodeId(), Mode.DIAGNOSTIC, state.context()), outputs, visited, List.of(new Diagnostic(code, id)));
    }

    private static double coordinate(Object value, String id) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || Math.abs(n.doubleValue()) > 10_000_000) throw invalid("INVALID_POSITION", id);
        return n.doubleValue();
    }
    private static String id(Object value, String code, String element) {
        if (!(value instanceof String s) || s.isBlank() || s.length() > 1024 || s.codePoints().anyMatch(Character::isISOControl)) throw invalid(code, element);
        return s;
    }
    private static Map<?, ?> object(Object value, String code, String element) {
        if (!(value instanceof Map<?, ?> m)) throw invalid(code, element);
        return m;
    }
    private static Map<String, Object> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException();
        var copy = new LinkedHashMap<String, Object>();
        map.forEach((key, item) -> { if (!(key instanceof String s)) throw new IllegalArgumentException(); else copy.put(s, item); });
        return copy;
    }
    private static Map<String, Object> immutableJsonMap(Map<String, ?> value) {
        if (value == null) return Map.of();
        var copy = new LinkedHashMap<String, Object>();
        value.forEach((key, item) -> { if (key == null) throw new IllegalArgumentException("Invalid context key"); copy.put(key, immutableJson(item, 0)); });
        return Collections.unmodifiableMap(copy);
    }
    private static Object immutableJson(Object value, int depth) {
        if (depth > 64) throw new IllegalArgumentException("Context too deep");
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        if (value instanceof Number n) {
            if (!(n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long
                    || n instanceof Float || n instanceof Double || n instanceof java.math.BigInteger || n instanceof java.math.BigDecimal)
                    || (n instanceof Double || n instanceof Float) && !Double.isFinite(n.doubleValue())) {
                throw new IllegalArgumentException("Invalid context number");
            }
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<String, Object>();
            map.forEach((k, v) -> { if (!(k instanceof String s)) throw new IllegalArgumentException("Invalid context key"); else result.put(s, immutableJson(v, depth + 1)); });
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) {
            var result = new ArrayList<>();
            for (Object item : list) result.add(immutableJson(item, depth + 1));
            return Collections.unmodifiableList(result);
        }
        throw new IllegalArgumentException("Unsupported context value");
    }
    private static Invalid invalid(String code, String id) { return new Invalid(new Diagnostic(code, id)); }
    private static final class Invalid extends RuntimeException {
        private final Diagnostic diagnostic;
        private Invalid(Diagnostic diagnostic) { this.diagnostic = diagnostic; }
    }
}
