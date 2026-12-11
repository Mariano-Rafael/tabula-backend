package com.tabula.tabula_backend.runtime;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Pure, deterministic prototype for local canvas execution. No persistence or NLP.
 * Compile once, then start and resume with already recognized intents/entities.
 */
public final class LocalRuntime {
    private static final int MAX_NODES = 5000;
    private static final int MAX_EDGES = 20000;
    private static final int MAX_PARENT_DEPTH = 64;
    private static final int MAX_STEPS = 500;
    private static final String DEFAULT_HANDLE = "__tabula_default_output__";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final Pattern COMPARISON = Pattern.compile("^\\$([A-Za-z0-9_]{1,128})\\s*(==|!=)\\s*\"([^\"\\\\]*)\"$");
    private static final Pattern REFERENCE = Pattern.compile("^\\$([A-Za-z0-9_]{1,128})$");

    private LocalRuntime() {}

    public enum Mode { WAITING, FINISHED, DIAGNOSTIC }
    public record Diagnostic(String code, String elementId) {}
    public record Output(String nodeId, String text) {}
    public record State(String currentNodeId, Mode mode, Map<String, Object> context) {
        public State {
            Objects.requireNonNull(mode);
            context = immutableJsonMap(context);
        }
    }
    public record Input(String text, String intent, Set<String> entities) {
        public Input {
            entities = entities == null ? Set.of() : Set.copyOf(entities);
        }
        public static Input empty() { return new Input(null, null, Set.of()); }
    }
    public record Result(State state, List<Output> outputs, List<String> visited, List<Diagnostic> diagnostics) {
        public Result {
            outputs = List.copyOf(outputs);
            visited = List.copyOf(visited);
            diagnostics = List.copyOf(diagnostics);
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
        private Graph(Map<String, Node> nodes, String start, Map<String, Object> initialContext) {
            this.nodes = Map.copyOf(nodes);
            this.start = start;
            this.initialContext = immutableJsonMap(initialContext);
        }
    }
    private enum Behavior { WAIT, ADVANCE }
    private enum ConditionKind { BOOLEAN, INTENT, ENTITY, REFERENCE, EQUALS, NOT_EQUALS }
    private record Condition(ConditionKind kind, String name, String expected) {}
    private record Edge(String target, boolean fallback) {}
    private record Position(double x, double y) {}
    private record Node(String id, Behavior behavior, String text, Condition condition, Map<String, Object> assignments,
                        Position absolute, List<Edge> children) {}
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
        try { initial = canvas.containsKey("variables") ? immutableJsonMap(stringMap(canvas.get("variables"))) : Map.of(); }
        catch (IllegalArgumentException ex) { throw invalid("INVALID_CONTEXT", null); }
        var drafts = new LinkedHashMap<String, Draft>();
        for (Object value : sourceNodes) {
            var item = object(value, "INVALID_NODE", null);
            String id = id(item.get("id"), "INVALID_NODE_ID", null);
            String type = item.get("type") instanceof String s ? s : "";
            if (!Set.of("group", "text", "standard", "question").contains(type)) throw invalid("UNSUPPORTED_NODE_TYPE", id);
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
            validateHandle(from, edge.get("sourceHandle"), edgeId);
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
            if (!pairs.add(source + "\u0000" + target + "\u0000" + fallback)) throw invalid("DUPLICATE_TRANSITION", edgeId);
            (fallback ? fallbackTargets : normalTargets).add(target);
            edges.computeIfAbsent(source, ignored -> new ArrayList<>()).add(new Edge(target, fallback));
        }
        String start = null;
        var nodes = new LinkedHashMap<String, Node>();
        for (Draft d : drafts.values()) {
            if ("group".equals(d.type())) {
                if (Boolean.TRUE.equals(d.data().get("isStart"))) throw invalid("INVALID_START_NODE", d.id());
                continue;
            }
            if (d.data().containsKey("isStart") && !(d.data().get("isStart") instanceof Boolean)) throw invalid("INVALID_START_NODE", d.id());
            if (Boolean.TRUE.equals(d.data().get("isStart"))) {
                if (start != null) throw invalid("MULTIPLE_START_NODES", d.id());
                start = d.id();
            }
            if (d.data().containsKey("isOpen") && !Boolean.FALSE.equals(d.data().get("isOpen"))) throw invalid("UNSUPPORTED_OPEN_NODE", d.id());
            if (d.data().containsKey("generative") && !Boolean.FALSE.equals(d.data().get("generative"))) throw invalid("UNSUPPORTED_GENERATIVE", d.id());
            if (d.data().containsKey("original") || d.data().containsKey("condition") || d.data().containsKey("conditions")) throw invalid("UNSUPPORTED_NODE_SEMANTICS", d.id());
            validateOutputs(d);
            if (d.data().get("text") != null && !(d.data().get("text") instanceof String)) throw invalid("INVALID_RESPONSE", d.id());
            String text = d.data().get("text") instanceof String s ? s : "";
            if (text.length() > 10000) throw invalid("RESPONSE_TOO_LARGE", d.id());
            var children = new ArrayList<>(edges.getOrDefault(d.id(), List.of()));
            children.sort(Comparator.comparing(Edge::fallback)
                    .thenComparingDouble(e -> positions.get(e.target()).y())
                    .thenComparingDouble(e -> positions.get(e.target()).x())
                    .thenComparing(Edge::target));
            boolean fallbackOnly = fallbackTargets.contains(d.id()) && !normalTargets.contains(d.id()) && !Boolean.TRUE.equals(d.data().get("isStart"));
            boolean noCondition = !d.data().containsKey("conditionType") && !d.data().containsKey("conditionValue");
            Condition condition = fallbackOnly && noCondition ? null : condition(d);
            Behavior behavior = behavior(d);
            nodes.put(d.id(), new Node(d.id(), behavior, text, condition, assignments(d), positions.get(d.id()), List.copyOf(children)));
        }
        if (start == null) throw invalid("START_NODE_REQUIRED", null);
        return new Graph(nodes, start, initial);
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

    private static void validateOutputs(Draft draft) {
        Object raw = draft.data().get("outputs");
        if (raw == null) return;
        if (!(raw instanceof List<?> outputs) || outputs.size() > 100) throw invalid("INVALID_OUTPUTS", draft.id());
        var ids = new HashSet<String>();
        for (Object value : outputs) {
            var output = object(value, "INVALID_OUTPUTS", draft.id());
            String outputId = id(output.get("id"), "INVALID_OUTPUTS", draft.id());
            if (!ids.add(outputId)) throw invalid("DUPLICATE_OUTPUT_ID", draft.id());
            Object response = output.get("response");
            if (response != null && (!(response instanceof String s) || !s.isEmpty())) throw invalid("UNSUPPORTED_OUTPUT_RESPONSE", draft.id());
        }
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

    private static Behavior behavior(Draft d) {
        if (d.data().containsKey("waitForUserInput")) {
            if (!(d.data().get("waitForUserInput") instanceof Boolean wait)) {
                throw invalid("INVALID_WAIT_BEHAVIOR", d.id());
            }
            return wait ? Behavior.WAIT : Behavior.ADVANCE;
        }
        return "question".equals(d.type()) ? Behavior.WAIT : Behavior.ADVANCE;
    }

    private static Condition condition(Draft d) {
        if (!(d.data().get("conditionType") instanceof String type) || !(d.data().get("conditionValue") instanceof String raw) || raw.isBlank()) {
            throw invalid("CONDITION_REQUIRED", d.id());
        }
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
            case "validation" -> {
                var comparison = COMPARISON.matcher(value);
                var reference = REFERENCE.matcher(value);
                if (comparison.matches()) yield new Condition("==".equals(comparison.group(2)) ? ConditionKind.EQUALS : ConditionKind.NOT_EQUALS, comparison.group(1), comparison.group(3));
                if (reference.matches()) yield new Condition(ConditionKind.REFERENCE, reference.group(1), null);
                throw invalid("UNSUPPORTED_CONDITION", d.id());
            }
            default -> throw invalid("UNSUPPORTED_CONDITION", d.id());
        };
    }

    private static Map<String, Object> assignments(Draft d) {
        Object value = d.data().get("variables");
        if (value == null) return Map.of();
        if (!(value instanceof List<?> list)) throw invalid("UNSUPPORTED_VARIABLES", d.id());
        var result = new LinkedHashMap<String, Object>();
        for (Object item : list) {
            var variable = object(item, "INVALID_VARIABLE", d.id());
            if (!"context".equals(variable.get("scope"))) throw invalid("UNSUPPORTED_VARIABLE_SCOPE", d.id());
            if (!(variable.get("name") instanceof String name) || !NAME.matcher(name).matches() || !(variable.get("value") instanceof String text)) throw invalid("INVALID_VARIABLE", d.id());
            if (result.containsKey(name)) throw invalid("DUPLICATE_VARIABLE", d.id());
            result.put(name, text);
        }
        return Collections.unmodifiableMap(result);
    }

    /** Initializes execution. The start condition is evaluated with no recognized intent/entity. */
    public static Result start(Graph graph, Map<String, Object> context) {
        Objects.requireNonNull(graph);
        var merged = new LinkedHashMap<String, Object>(graph.initialContext);
        try {
            merged.putAll(immutableJsonMap(context));
        } catch (IllegalArgumentException ex) {
            return failure(new State(null, Mode.DIAGNOSTIC, Map.of()), "INVALID_CONTEXT", null, List.of(), List.of());
        }
        var state = new State(null, Mode.WAITING, merged);
        Node first = graph.nodes.get(graph.start);
        if (!matches(first.condition(), Input.empty(), state.context())) return failure(state, "START_CONDITION_NOT_MET", first.id(), List.of(), List.of());
        return run(graph, state, first.id(), Input.empty());
    }

    /** Processes one new input only when the previous state is waiting. */
    public static Result resume(Graph graph, State state, Input input) {
        Objects.requireNonNull(graph);
        Objects.requireNonNull(state);
        Objects.requireNonNull(input);
        if (state.mode() != Mode.WAITING || state.currentNodeId() == null || !graph.nodes.containsKey(state.currentNodeId())
                || graph.nodes.get(state.currentNodeId()).behavior() != Behavior.WAIT) {
            return failure(state, "INVALID_RUNTIME_STATE", state.currentNodeId(), List.of(), List.of());
        }
        Node current = graph.nodes.get(state.currentNodeId());
        if (current.children().isEmpty()) return new Result(new State(current.id(), Mode.FINISHED, state.context()), List.of(), List.of(), List.of());
        String next = choose(current, graph, input, state.context());
        if (next == null) return failure(state, "NO_MATCHING_TRANSITION", current.id(), List.of(), List.of());
        return run(graph, state, next, input);
    }

    private static Result run(Graph graph, State original, String first, Input input) {
        var context = new LinkedHashMap<>(original.context());
        var outputs = new ArrayList<Output>();
        var visited = new ArrayList<String>();
        String id = first;
        for (int step = 0; step < MAX_STEPS; step++) {
            Node node = graph.nodes.get(id);
            visited.add(id);
            context.putAll(node.assignments());
            if (!node.text().isEmpty()) outputs.add(new Output(id, node.text()));
            if (node.behavior() == Behavior.WAIT) return new Result(new State(id, Mode.WAITING, context), outputs, visited, List.of());
            if (node.children().isEmpty()) return new Result(new State(id, Mode.FINISHED, context), outputs, visited, List.of());
            String next = choose(node, graph, input, context);
            if (next == null) return failure(new State(id, Mode.DIAGNOSTIC, context), "NO_MATCHING_TRANSITION", id, outputs, visited);
            id = next;
        }
        return failure(new State(id, Mode.DIAGNOSTIC, context), "STEP_LIMIT_EXCEEDED", id, outputs, visited);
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
        Object value = context.get(condition.name());
        return switch (condition.kind()) {
            case BOOLEAN -> "true".equals(condition.name());
            case INTENT -> condition.name().equals(input.intent());
            case ENTITY -> input.entities().contains(condition.name());
            case REFERENCE -> Boolean.TRUE.equals(value) || value instanceof String s && !s.isEmpty();
            case EQUALS -> value instanceof String s && s.equals(condition.expected());
            case NOT_EQUALS -> value instanceof String s && !s.equals(condition.expected());
        };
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
