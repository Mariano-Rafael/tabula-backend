package com.tabula.tabula_backend.runtime;

import org.junit.jupiter.api.Test;
import java.util.*;
import static com.tabula.tabula_backend.runtime.LocalRuntime.*;
import static org.assertj.core.api.Assertions.*;

class LocalRuntimeTests {
    private static Map<String, Object> node(String id, String type, int x, int y, String conditionType, String conditionValue) {
        var data = new LinkedHashMap<String, Object>();
        data.put("text", id);
        if (conditionType != null) data.put("conditionType", conditionType);
        if (conditionValue != null) data.put("conditionValue", conditionValue);
        var node = new LinkedHashMap<String, Object>();
        node.put("id", id); node.put("type", type); node.put("position", Map.of("x", x, "y", y)); node.put("data", data);
        return node;
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> node) { return (Map<String, Object>) node.get("data"); }
    private static Map<String, Object> start(String id, String type) {
        var node = node(id, type, 0, 0, "boolean", "true");
        data(node).put("isStart", true);
        return node;
    }
    private static Map<String, Object> edge(String id, String from, String to, boolean fallback) {
        return Map.of("id", id, "source", from, "target", to, "data", Map.of("isFallback", fallback));
    }
    private static Map<String, Object> canvas(List<?> nodes, List<?> edges) {
        return new LinkedHashMap<>(Map.of("schemaVersion", 1, "nodes", nodes, "edges", edges, "viewport", Map.of("x", 0, "y", 0, "zoom", 1)));
    }
    private static Graph graph(List<?> nodes, List<?> edges) {
        var result = LocalRuntime.compile(canvas(nodes, edges));
        assertThat(result.diagnostics()).isEmpty();
        assertThat(result.graph()).isNotNull();
        return result.graph();
    }
    private static void invalid(Map<String, ?> canvas, String code) {
        var result = LocalRuntime.compile(canvas);
        assertThat(result.valid()).isFalse();
        assertThat(result.diagnostics()).extracting(Diagnostic::code).containsExactly(code);
    }
    private static Input input(String intent, String... entities) { return new Input("texto sem classificação", intent, Set.of(entities)); }

    @Test void waitEmitsOnceAndResumesOnlyOnInput() {
        var a = start("a", "question"); var b = node("b", "question", 0, 1, "boolean", "true");
        var graph = graph(List.of(a, b), List.of(edge("e", "a", "b", false)));
        var first = LocalRuntime.start(graph, Map.of());
        assertThat(first.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(first.visited()).containsExactly("a");
        assertThat(first.outputs()).extracting(Output::text).containsExactly("a");
        var result = resume(graph, first.state(), input(null));
        assertThat(result.visited()).containsExactly("b");
        assertThat(result.outputs()).extracting(Output::text).containsExactly("b");
        assertThat(result.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(resume(graph, result.state(), input(null)).state().mode()).isEqualTo(Mode.FINISHED);
    }

    @Test void normalMatchesBeforeFallbackAndChildrenOrderedByAbsolutePositionThenXThenId() {
        var root = start("root", "question");
        var group = node("group", "group", 0, 100, null, null);
        var bottom = node("bottom", "question", 0, 20, "boolean", "true"); bottom.put("parentId", "group");
        var tiedZ = node("z", "question", 9, 110, "boolean", "true");
        var tiedA = node("a", "question", 9, 110, "boolean", "true");
        var fallback = node("fallback", "question", 0, -100, null, null);
        var g = graph(List.of(root, group, bottom, tiedZ, fallback, tiedA), List.of(
                edge("1", "root", "bottom", false), edge("2", "root", "z", false), edge("3", "root", "fallback", true), edge("4", "root", "a", false)));
        var result = resume(g, LocalRuntime.start(g, Map.of()).state(), input(null));
        assertThat(result.visited()).containsExactly("a");
    }

    @Test void advancesWithSameRecognizedInputAndUpdatedContext() {
        var root = start("root", "question");
        var middle = node("middle", "text", 0, 0, "intent", "pagamento");
        data(middle).put("variables", List.of(Map.of("id", "v", "name", "cliente", "value", "ativo", "scope", "context")));
        var done = node("done", "question", 0, 0, "validation", "$cliente == \"ativo\"");
        var g = graph(List.of(root, middle, done), List.of(edge("1", "root", "middle", false), edge("2", "middle", "done", false)));
        var result = resume(g, LocalRuntime.start(g, Map.of()).state(), input("pagamento"));
        assertThat(result.visited()).containsExactly("middle", "done");
        assertThat(result.outputs()).extracting(Output::text).containsExactly("middle", "done");
        assertThat(result.state().context()).containsEntry("cliente", "ativo");
    }

    @Test void fallbackIsLocalAndOverridesItsDestinationConditionOnlyForThatEdge() {
        var root = start("root", "question");
        var mid = node("mid", "text", 0, 0, "intent", "pagamento");
        var shared = node("shared", "question", 0, 0, "intent", "suporte");
        var other = node("other", "question", 0, 1, null, null);
        var g = graph(List.of(root, mid, shared, other), List.of(edge("1", "root", "mid", false), edge("2", "root", "shared", false), edge("3", "root", "other", true), edge("4", "mid", "shared", true)));
        var initial = LocalRuntime.start(g, Map.of()).state();
        assertThat(resume(g, initial, input("pagamento")).visited()).containsExactly("mid", "shared");
        assertThat(resume(g, initial, input("suporte")).visited()).containsExactly("shared");
        assertThat(resume(g, initial, input("outro")).visited()).containsExactly("other");
    }

    @Test void noMatchHasDiagnosticAndNoGlobalSearch() {
        var root = start("root", "question");
        var child = node("child", "question", 0, 0, "boolean", "false");
        var global = node("global", "text", 0, 0, "boolean", "true");
        var g = graph(List.of(root, child, global), List.of(edge("1", "root", "child", false)));
        var result = resume(g, LocalRuntime.start(g, Map.of()).state(), input(null));
        assertThat(result.state().mode()).isEqualTo(Mode.DIAGNOSTIC);
        assertThat(result.diagnostics()).extracting(Diagnostic::code).containsExactly("NO_MATCHING_TRANSITION");
        assertThat(result.visited()).isEmpty();
    }

    @Test void intentAndEntityCompareRecognizedIdentifiersNotText() {
        var root = start("root", "question");
        var intent = node("intent", "question", 0, 0, "intent", "pagamento");
        var entity = node("entity", "question", 0, 1, "entity", "cidade");
        var fallback = node("fallback", "question", 0, 2, null, null);
        var g = graph(List.of(root, intent, entity, fallback), List.of(edge("1", "root", "intent", false), edge("2", "root", "entity", false), edge("3", "root", "fallback", true)));
        var state = LocalRuntime.start(g, Map.of()).state();
        assertThat(resume(g, state, new Input("pagamento cidade", null, Set.of())).visited()).containsExactly("fallback");
        assertThat(resume(g, state, input(null, "cidade")).visited()).containsExactly("entity");
        assertThat(resume(g, state, input("pagamento", "cidade")).visited()).containsExactly("intent");
    }

    @Test void limitsAutomaticCyclesAndResetsLimitForEachWait() {
        var a = start("a", "text");
        var g = graph(List.of(a), List.of(edge("loop", "a", "a", false)));
        var result = LocalRuntime.start(g, Map.of());
        assertThat(result.diagnostics()).extracting(Diagnostic::code).containsExactly("STEP_LIMIT_EXCEEDED");
        assertThat(result.visited()).hasSize(500);
        var wait = start("w", "question");
        var waiting = graph(List.of(wait), List.of(edge("loop", "w", "w", false)));
        var state = LocalRuntime.start(waiting, Map.of()).state();
        for (int i = 0; i < 510; i++) {
            var step = resume(waiting, state, input(null));
            assertThat(step.diagnostics()).isEmpty();
            state = step.state();
        }
        assertThat(state.mode()).isEqualTo(Mode.WAITING);
    }

    @Test void validatesStartsFallbackTopologyAndUnsupportedFeatures() {
        var a = start("a", "text"); var b = node("b", "question", 0, 0, "boolean", "true"); var c = node("c", "question", 0, 0, "boolean", "true");
        invalid(canvas(List.of(b), List.of()), "START_NODE_REQUIRED");
        invalid(canvas(List.of(a, start("x", "text")), List.of()), "MULTIPLE_START_NODES");
        invalid(canvas(List.of(a, a), List.of()), "DUPLICATE_NODE_ID");
        invalid(canvas(List.of(a, b, c), List.of(edge("1", "a", "b", true), edge("2", "a", "c", true))), "MULTIPLE_FALLBACKS");
        invalid(canvas(List.of(a), List.of(edge("e", "a", "missing", false))), "EDGE_NODE_NOT_FOUND");
        var invalidCondition = start("x", "question"); data(invalidCondition).put("conditionValue", "maybe");
        invalid(canvas(List.of(invalidCondition), List.of()), "INVALID_BOOLEAN_CONDITION");
        var generative = start("x", "question"); data(generative).put("generative", true);
        invalid(canvas(List.of(generative), List.of()), "UNSUPPORTED_GENERATIVE");
        var open = start("x", "question"); data(open).put("isOpen", true);
        invalid(canvas(List.of(open), List.of()), "UNSUPPORTED_OPEN_NODE");
        invalid(canvas(List.of(node("x", "options", 0, 0, "boolean", "true")), List.of()), "UNSUPPORTED_NODE_TYPE");
    }

    @Test void validatesExpressionAndSourceHandle() {
        var root = start("root", "question");
        var bad = node("bad", "text", 0, 0, "validation", "$a > 5");
        invalid(canvas(List.of(root, bad), List.of()), "UNSUPPORTED_CONDITION");
        var child = node("child", "text", 0, 0, "boolean", "true");
        var e = Map.of("id", "e", "source", "root", "target", "child", "sourceHandle", "missing");
        invalid(canvas(List.of(root, child), List.of(e)), "SOURCE_HANDLE_NOT_FOUND");
        data(root).put("outputs", List.of(Map.of("id", "out", "response", "não ignorar")));
        invalid(canvas(List.of(root, child), List.of()), "UNSUPPORTED_OUTPUT_RESPONSE");
        data(root).put("outputs", List.of(Map.of("id", "out"), Map.of("id", "out")));
        invalid(canvas(List.of(root, child), List.of()), "DUPLICATE_OUTPUT_ID");
    }

    @Test void copiesNestedContextAndCanvasAndDoesNotMutateCaller() {
        var a = start("a", "text");
        data(a).put("variables", List.of(Map.of("name", "name", "value", "new", "scope", "context")));
        var document = canvas(List.of(a), List.of());
        var inner = new ArrayList<>(List.of("old"));
        var context = new LinkedHashMap<String, Object>(); context.put("nested", inner); context.put("name", "old");
        var compilation = LocalRuntime.compile(document);
        data(a).put("text", "changed after compile");
        var result = LocalRuntime.start(compilation.graph(), context);
        inner.add("modified");
        assertThat(result.outputs()).extracting(Output::text).containsExactly("a");
        assertThat(result.state().context()).containsEntry("name", "new").containsEntry("nested", List.of("old"));
        assertThat(context.get("name")).isEqualTo("old");
        assertThatThrownBy(() -> result.state().context().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void explicitWaitFlagOverridesNodeType() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", true);
        var child = node("child", "question", 0, 10, "boolean", "true");
        data(child).put("waitForUserInput", false);
        var end = node("end", "question", 0, 20, "boolean", "true");
        var g = graph(List.of(root, child, end), List.of(edge("1", "root", "child", false), edge("2", "child", "end", false)));
        var initial = LocalRuntime.start(g, Map.of());
        assertThat(initial.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(initial.visited()).containsExactly("root");
        var next = resume(g, initial.state(), input(null));
        assertThat(next.visited()).containsExactly("child", "end");
        assertThat(next.state().mode()).isEqualTo(Mode.WAITING);
    }

    @Test void nonBooleanWaitFlagIsRejected() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", "true");
        invalid(canvas(List.of(root), List.of()), "INVALID_WAIT_BEHAVIOR");
        data(root).put("waitForUserInput", null);
        invalid(canvas(List.of(root), List.of()), "INVALID_WAIT_BEHAVIOR");
    }

    @Test void automaticTrueIsEvaluatedImmediatelyAndFalseDoesNotMatch() {
        var root = start("root", "text");
        var no = node("no", "question", 0, 0, "boolean", "false");
        var yes = node("yes", "question", 0, 20, "boolean", "true");
        var g = graph(List.of(root, no, yes), List.of(edge("1", "root", "yes", false), edge("2", "root", "no", false)));
        var result = LocalRuntime.start(g, Map.of());
        assertThat(result.visited()).containsExactly("root", "yes");
        assertThat(result.state().mode()).isEqualTo(Mode.WAITING);
    }

    @Test void rootConditionsContextAndMissingVariablesBehaveDeterministically() {
        var root = start("root", "text");
        data(root).put("conditionType", "validation");
        data(root).put("conditionValue", "$cliente != \"inativo\"");
        var g = graph(List.of(root), List.of());
        assertThat(LocalRuntime.start(g, Map.of()).diagnostics()).extracting(Diagnostic::code).containsExactly("START_CONDITION_NOT_MET");
        assertThat(LocalRuntime.start(g, Map.of("cliente", "ativo")).state().mode()).isEqualTo(Mode.FINISHED);
        assertThat(LocalRuntime.start(g, Map.of("cliente", 123)).diagnostics()).extracting(Diagnostic::code).containsExactly("START_CONDITION_NOT_MET");
        assertThat(LocalRuntime.start(g, Map.of("invalid", new Object())).diagnostics()).extracting(Diagnostic::code).containsExactly("INVALID_CONTEXT");
    }

    @Test void missingAndUnsupportedSemanticsAreNotDefaulted() {
        var root = start("root", "question");
        var missing = node("missing", "text", 0, 0, null, null);
        invalid(canvas(List.of(root, missing), List.of(edge("normal", "root", "missing", false))), "CONDITION_REQUIRED");
        data(root).put("condition", "#something");
        invalid(canvas(List.of(root), List.of()), "UNSUPPORTED_NODE_SEMANTICS");
        data(root).remove("condition");
        var ibm = canvas(List.of(root), List.of()); ibm.put("ibm", Map.of());
        invalid(ibm, "UNSUPPORTED_IBM_CONTENT");
        data(root).put("variables", List.of(Map.of("name", "local", "value", "x", "scope", "node")));
        invalid(canvas(List.of(root), List.of()), "UNSUPPORTED_VARIABLE_SCOPE");
    }

    @Test void validatesParentsAndUnknownTargetHandles() {
        var root = start("root", "question");
        var target = node("target", "text", 0, 0, "boolean", "true");
        var link = Map.of("id", "e", "source", "root", "target", "target", "targetHandle", "different");
        invalid(canvas(List.of(root, target), List.of(link)), "UNSUPPORTED_TARGET_HANDLE");
        var a = node("a", "group", 0, 0, null, null); a.put("parentId", "b");
        var b = node("b", "group", 0, 0, null, null); b.put("parentId", "a");
        invalid(canvas(List.of(root, a, b), List.of()), "PARENT_CYCLE");
    }

    @Test void fallbackCanShareTargetWithNormalTransition() {
        var root = start("root", "question");
        var shared = node("shared", "question", 0, 0, "intent", "ok");
        var g = graph(List.of(root, shared), List.of(edge("normal", "root", "shared", false), edge("fallback", "root", "shared", true)));
        var state = LocalRuntime.start(g, Map.of()).state();
        assertThat(resume(g, state, input("other")).visited()).containsExactly("shared");
    }

    @Test void startConditionIsCheckedAndTerminalStateCannotResume() {
        var a = start("a", "text"); data(a).put("conditionValue", "false");
        var g = graph(List.of(a), List.of());
        var result = LocalRuntime.start(g, Map.of());
        assertThat(result.diagnostics()).extracting(Diagnostic::code).containsExactly("START_CONDITION_NOT_MET");
        assertThat(resume(g, result.state(), input(null)).diagnostics()).extracting(Diagnostic::code).containsExactly("INVALID_RUNTIME_STATE");
    }
}
