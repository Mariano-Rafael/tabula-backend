package com.tabula.tabula_backend.flow.service;

import java.util.*;

import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;

/**
 * First authoring contract: classic standard text nodes, explicit parent/order/jump relations.
 */
@Component
public class ClassicDialogTranslator {
    private final ObjectMapper json;
    private final FlowJsonCodec codec;
    private final FlowDiagramProjector projector;

    public ClassicDialogTranslator(ObjectMapper json, FlowJsonCodec codec, FlowDiagramProjector projector) {
        this.json = json;
        this.codec = codec;
        this.projector = projector;
    }

    public String importSkill(Map<String, Object> skill) {
        return importSkill(skill, null);
    }

    public String importSkill(Map<String, Object> skill, com.tabula.tabula_backend.flow.dto.FlowLayoutDtos.View layout) {
        String raw = codec.encode(skill);
        codec.validate(raw, FlowType.DIALOG);
        var projection = projector.project("import", "VERSION", null, null, raw, layout);
        // A partial projection must never silently replace the full skill at publication time.
        if (projection.diagnostics().stream().anyMatch(d -> "ERROR".equals(d.severity()))) {
            throw unsupported();
        }
        var nodes = new ArrayList<Map<String, Object>>();
        for (var node : projection.nodes()) {
            var data = new LinkedHashMap<String, Object>();
            data.put("label", node.data().label());
            data.put("title", node.data().original().getOrDefault("title", node.data().label()));
            data.put("sourceId", node.data().sourceId());
            data.put("conditions", node.data().condition());
            data.put("original", node.data().original());
            data.put("collapsed", node.data().collapsed());
            var converted = new LinkedHashMap<String, Object>();
            converted.put("id", node.id());
            converted.put("type", node.data().layoutOnly() ?
                    ("group".equals(node.type()) ? "group" : Objects.toString(node.data().kind(), "visual")) : "ibmDialog");
            converted.put("position", node.position());
            converted.put("data", data);
            if (node.parentId() != null) {
                converted.put("parentId", node.parentId());
            }
            if (node.style() != null) {
                converted.put("style", node.style());
            }
            nodes.add(converted);
        }
        var canvas = new LinkedHashMap<String, Object>();
        canvas.put("schemaVersion", 1);
        canvas.put("nodes", nodes);
        canvas.put("edges", projection.edges());
        canvas.put("viewport", projection.viewport() != null ? projection.viewport() : Map.of("x", 0, "y", 0, "zoom", 1));
        canvas.put("variables", Map.of());
        canvas.put("ibm", skill);
        String result = codec.encode(canvas);
        codec.validate(result, FlowType.LOCAL);
        return result;
    }

    @SuppressWarnings("unchecked")
    public String exportSkill(String raw) {
        codec.validate(raw, FlowType.LOCAL);
        var root = (Map<String, Object>) json.readerFor(Object.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).readValue(raw);
        var skill = root.get("ibm") instanceof Map<?, ?> original ? new LinkedHashMap<>((Map<String, Object>) original) : new LinkedHashMap<String, Object>();
        var workspace = skill.get("workspace") instanceof Map<?, ?> original ? new LinkedHashMap<>((Map<String, Object>) original) : new LinkedHashMap<String, Object>();
        root = normalize(root);
        var nodes = new LinkedHashMap<String, Map<String, Object>>();
        var sourceIds = new HashSet<String>();
        var yPosition = new HashMap<String, Double>();
        var behavior = new HashMap<String, String>();
        for (var item : (List<Map<String, Object>>) root.get("nodes")) {
            if (!(item.get("type") instanceof String type) || !Set.of("text", "question", "standard", "ibmDialog", "folder").contains(type)) {
                throw unsupported();
            }
            var data = (Map<String, Object>) item.get("data");
            var node = data.get("original") instanceof Map<?, ?> original ? new LinkedHashMap<>((Map<String, Object>) original) : new LinkedHashMap<String, Object>();
            yPosition.put((String) item.get("id"), yOf(item));
            if ("folder".equals(type)) {
                node.put("type", "folder");
                String id = data.get("sourceId") instanceof String s ? s : "node_" + codec.requestHash(item.get("id"));
                if (!id.matches("[A-Za-z0-9_.-]{1,128}") || !sourceIds.add(id)) {
                    throw unsupported();
                }
                node.put("dialog_node", id);
                if (data.get("title") != null) {
                    node.put("title", text(data.get("title"), 512));
                }
                behavior.put((String) item.get("id"), "folder");
                nodes.put((String) item.get("id"), node);
                continue;
            }
            if (!"standard".equals(node.getOrDefault("type", "standard"))) {
                throw unsupported();
            }
            String id = data.get("sourceId") instanceof String s ? s : "node_" + codec.requestHash(item.get("id"));
            if (!id.matches("[A-Za-z0-9_.-]{1,128}") || !sourceIds.add(id)) {
                throw unsupported();
            }
            node.put("dialog_node", id);
            node.put("type", "standard");
            if (data.get("title") != null) {
                node.put("title", text(data.get("title"), 512));
            }
            if (data.get("conditions") != null) {
                node.put("conditions", text(data.get("conditions"), 2048));
            } else if (!node.containsKey("conditions")) {
                node.put("conditions", "true");
            }
            if (data.containsKey("text")) {
                replaceText(node, text(data.get("text"), 10000));
            }
            if (data.containsKey("variables")) {
                if (!(data.get("variables") instanceof Map<?, ?>)) {
                    throw unsupported();
                }
                node.put("context", data.get("variables"));
            }
            if (node.get("next_step") instanceof Map<?, ?> next && !"jump_to".equals(next.get("behavior"))) {
                throw unsupported();
            }
            node.remove("parent");
            node.remove("previous_sibling");
            node.remove("next_step");
            behavior.put((String) item.get("id"), "question".equals(type) ? "question" : "standard");
            nodes.put((String) item.get("id"), node);
        }
        var previous = new HashMap<String, String>();
        var parents = new HashMap<String, String>();
        var jumps = new HashSet<String>();
        for (var edge : (List<Map<String, Object>>) root.get("edges")) {
            var from = nodes.get(edge.get("source"));
            var to = nodes.get(edge.get("target"));
            if (from == null || to == null) {
                continue;
            }
            String fromId = (String) from.get("dialog_node"), toId = (String) to.get("dialog_node");
            var data = edge.get("data") instanceof Map<?, ?> m ? m : Map.of();
            String relation = data.get("relation") instanceof String s ? s : null;
            if (relation == null) {
                continue; // visual edge: vertical position drives the sibling order
            }
            switch (relation) {
                case "PARENT" -> {
                    if (parents.put(toId, fromId) != null) {
                        throw unsupported();
                    }
                    to.put("parent", fromId);
                }
                case "EVALUATION_ORDER" -> {
                    if (previous.put(toId, fromId) != null) {
                        throw unsupported();
                    }
                    to.put("previous_sibling", fromId);
                }
                case "JUMP" -> {
                    if (!jumps.add(fromId)) {
                        throw unsupported();
                    }
                    String selector = data.get("selector") instanceof String s ? s : "body";
                    if (!Set.of("body", "condition").contains(selector)) {
                        throw unsupported();
                    }
                    from.put("next_step", Map.of("behavior", "jump_to", "dialog_node", toId, "selector", selector));
                }
                default -> throw unsupported();
            }
        }
        var byId = new HashMap<String, Map<String, Object>>();
        nodes.values().forEach(n -> byId.put((String) n.get("dialog_node"), n));
        acyclic(parents);
        acyclic(previous);
        if (previous.isEmpty()) {
            var groups = new LinkedHashMap<String, List<Map.Entry<String, Map<String, Object>>>>();
            for (var e : nodes.entrySet()) {
                if ("folder".equals(e.getValue().get("type"))) {
                    continue;
                }
                groups.computeIfAbsent(Objects.toString(e.getValue().get("parent"), ""), k -> new ArrayList<>()).add(e);
            }
            for (var group : groups.values()) {
                group.sort(Comparator.comparingDouble(e -> yPosition.getOrDefault(e.getKey(), 0.0)));
                String prior = null;
                for (var e : group) {
                    if (prior != null) {
                        e.getValue().put("previous_sibling", prior);
                    }
                    prior = (String) e.getValue().get("dialog_node");
                }
            }
            for (var e : nodes.entrySet()) {
                var n = e.getValue();
                if ("standard".equals(behavior.get(e.getKey())) && !n.containsKey("next_step")) {
                    n.put("next_step", Map.of("behavior", "skip_user_input"));
                }
            }
        }
        var heads = new HashMap<String, Integer>();
        var successors = new HashSet<String>();
        for (var n : nodes.values()) {
            if ("folder".equals(n.get("type"))) {
                continue;
            }
            String group = Objects.toString(n.get("parent"), "");
            if (n.get("previous_sibling") instanceof String prior) {
                if (!Objects.equals(n.get("parent"), byId.get(prior).get("parent")) || !successors.add(prior)) {
                    throw unsupported();
                }
            } else {
                heads.merge(group, 1, Integer::sum);
            }
        }
        if (heads.values().stream().anyMatch(count -> count != 1)) {
            throw unsupported();
        }
        if (root.get("variables") instanceof Map<?, ?> variables && !variables.isEmpty()) {
            if (nodes.isEmpty()) {
                throw unsupported();
            }
            var first = nodes.values().iterator().next();
            var context = new LinkedHashMap<String, Object>();
            context.putAll((Map<String, Object>) variables);
            if (first.get("context") instanceof Map<?, ?> c) {
                context.putAll((Map<String, Object>) c);
            }
            first.put("context", context);
        }
        workspace.put("dialog_nodes", new ArrayList<>(nodes.values()));
        workspace.putIfAbsent("intents", List.of());
        workspace.putIfAbsent("entities", List.of());
        skill.put("type", "dialog");
        skill.put("workspace", workspace);
        String result = codec.encode(skill);
        codec.validate(result, FlowType.DIALOG);
        return result;
    }

    /**
     * Converts the canvas model (structured conditions, visual edges, module groups) into the IBM-like shape
     * consumed below: raw {@code conditions}, {@code data.relation} on edges, and {@code variables} as a context map.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalize(Map<String, Object> root) {
        var sourceNodes = (List<Map<String, Object>>) root.get("nodes");
        var sourceEdges = (List<Map<String, Object>>) root.get("edges");
        var nodes = new ArrayList<Map<String, Object>>();
        var folders = new HashSet<String>();
        for (var item : sourceNodes) {
            String type = item.get("type") instanceof String t ? t : "text";
            var data = item.get("data") instanceof Map<?, ?> d ? new LinkedHashMap<>((Map<String, Object>) d) : new LinkedHashMap<String, Object>();
            if ("generative".equals(type)) {
                type = "text";
            } else if ("group".equals(type)) {
                type = "folder";
                folders.add((String) item.get("id"));
            }
            if (data.get("title") == null && data.get("label") instanceof String label) {
                data.put("title", label);
            }
            deriveConditions(data);
            normalizeVariables(data);
            var copy = new LinkedHashMap<String, Object>(item);
            copy.put("type", type);
            copy.put("data", data);
            nodes.add(copy);
        }
        var edges = new ArrayList<Map<String, Object>>();
        for (var n : nodes) {
            if (n.get("parentId") instanceof String parent && folders.contains(parent)) {
                edges.add(edge((String) n.get("parentId"), (String) n.get("id"), "PARENT", null));
            }
        }
        for (var e : sourceEdges) {
            if (e.get("data") instanceof Map<?, ?> d && d.get("relation") instanceof String relation) {
                String selector = d.get("selector") instanceof String s ? s : null;
                edges.add(edge((String) e.get("source"), (String) e.get("target"), relation, selector));
            }
            // Visual edges without a relation are ignored: vertical position drives the sibling order.
        }
        var out = new LinkedHashMap<String, Object>(root);
        out.put("nodes", nodes);
        out.put("edges", edges);
        return out;
    }

    private static Map<String, Object> edge(String source, String target, String relation, String selector) {
        var data = new LinkedHashMap<String, Object>();
        data.put("relation", relation);
        if (selector != null) {
            data.put("selector", selector);
        }
        var e = new LinkedHashMap<String, Object>();
        e.put("source", source);
        e.put("target", target);
        e.put("data", data);
        return e;
    }

    private void deriveConditions(Map<String, Object> data) {
        if (data.get("conditions") instanceof String c && !c.isBlank()) {
            return;
        }
        if (data.get("condition") instanceof String c && !c.isBlank()) {
            data.put("conditions", c);
            return;
        }
        String value = data.get("conditionValue") instanceof String v ? v : null;
        if (value == null || value.isBlank()) {
            return;
        }
        String type = data.get("conditionType") instanceof String t ? t : "intent";
        String conditions = switch (type) {
            case "entity" -> "@" + value;
            case "validation", "boolean" -> value;
            default -> "#" + value;
        };
        data.put("conditions", conditions);
    }

    private static void normalizeVariables(Map<String, Object> data) {
        if (!(data.get("variables") instanceof List<?> vars)) {
            return;
        }
        var context = new LinkedHashMap<String, Object>();
        for (var v : vars) {
            if (v instanceof Map<?, ?> vm && "context".equals(vm.get("scope")) && vm.get("name") instanceof String name) {
                context.put(name, vm.get("value"));
            }
        }
        if (context.isEmpty()) {
            data.remove("variables");
        } else {
            data.put("variables", context);
        }
    }

    private static double yOf(Map<String, Object> item) {
        if (item.get("position") instanceof Map<?, ?> pos && pos.get("y") instanceof Number y) {
            return y.doubleValue();
        }
        return 0.0;
    }

    private static void acyclic(Map<String, String> links) {
        var done = new HashSet<String>();
        for (String start : links.keySet()) {
            var seen = new HashSet<String>();
            String cursor = start;
            while (cursor != null && !done.contains(cursor)) {
                if (!seen.add(cursor)) {
                    throw unsupported();
                }
                cursor = links.get(cursor);
            }
            done.addAll(seen);
        }
    }

    private static String text(Object value, int max) {
        if (!(value instanceof String s) || s.length() > max) {
            throw unsupported();
        }
        return s;
    }

    @SuppressWarnings("unchecked")
    private static void replaceText(Map<String, Object> node, String text) {
        var output = node.get("output") instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<String, Object>();
        if (output.containsKey("text")) {
            throw unsupported(); // Legacy expression/output form needs a separate mapping.
        }
        if (output.containsKey("generic") && !(output.get("generic") instanceof List<?>)) {
            throw unsupported();
        }
        var generic = output.get("generic") instanceof List<?> list ? new ArrayList<>((List<Object>) list) : new ArrayList<Object>();
        if (generic.isEmpty()) {
            generic.add(Map.of("response_type", "text", "values", List.of(Map.of("text", text))));
        } else {
            if (!(generic.getFirst() instanceof Map<?, ?> first) || !"text".equals(first.get("response_type"))) {
                throw unsupported();
            }
            var response = new LinkedHashMap<>((Map<String, Object>) first);
            if (!(response.get("values") instanceof List<?> list) || list.isEmpty() || !(list.getFirst() instanceof Map<?, ?> value) || value.containsKey("text_expression")) {
                throw unsupported();
            }
            var values = new ArrayList<>((List<Object>) list);
            var replacement = new LinkedHashMap<>((Map<String, Object>) value);
            replacement.put("text", text);
            values.set(0, replacement);
            response.put("values", values);
            generic.set(0, response);
        }
        output.put("generic", generic);
        node.put("output", output);
    }

    private static FlowException unsupported() {
        return new FlowException(HttpStatus.UNPROCESSABLE_ENTITY, "DIALOG_TRANSLATION_UNSUPPORTED", "O canvas contém elementos incompatíveis com o contrato inicial de Dialog clássico.");
    }
}
