package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.runtime.webhook.WebhookExecutor;
import com.tabula.tabula_backend.runtime.webhook.WebhookHttpClient;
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
        data(middle).put("variables", List.of(Map.of("id", "v", "name", "$cliente", "value", "ativo", "scope", "context")));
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
        var generative = start("x", "question"); data(generative).put("generative", "sim");
        invalid(canvas(List.of(generative), List.of()), "INVALID_GENERATIVE");
        var open = start("x", "question"); data(open).put("isOpen", "sim");
        invalid(canvas(List.of(open), List.of()), "INVALID_OPEN_NODE");
        invalid(canvas(List.of(node("x", "unknown", 0, 0, "boolean", "true")), List.of()), "UNSUPPORTED_NODE_TYPE");
    }

    @Test void validatesExpressionAndSourceHandle() {
        var root = start("root", "question");
        var bad = node("bad", "text", 0, 0, "validation", "$a =~ \"x\"");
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
        data(a).put("variables", List.of(Map.of("name", "$name", "value", "new", "scope", "context")));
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
        data(root).put("variables", List.of(Map.of("name", "$local", "value", "x", "scope", "invalid")));
        invalid(canvas(List.of(root), List.of()), "UNSUPPORTED_VARIABLE_SCOPE");
        data(root).put("variables", List.of(Map.of("name", "sem_cifrao", "value", "x", "scope", "context")));
        invalid(canvas(List.of(root), List.of()), "INVALID_VARIABLE");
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

    @Test void supportsOptionsNodeWithButtonsOutputResponseAndFallback() {
        var menu = start("menu", "options");
        data(menu).put("text", "Escolha um atendimento:");
        data(menu).put("outputs", List.of(
                Map.of("id", "opt-boleto", "name", "Segunda via", "response", "Certo, vou emitir seu boleto."),
                Map.of("id", "opt-suporte", "name", "Suporte técnico")
        ));
        var boleto = node("boleto", "question", 0, 100, null, null);
        data(boleto).put("text", "Informe seu CPF.");
        var suporte = node("suporte", "question", 0, 200, "intent", "");
        data(suporte).put("text", "Descreva o problema.");
        var fallback = node("fb", "question", 0, 300, null, null);
        data(fallback).put("text", "Opção não reconhecida.");

        var e1 = Map.<String, Object>of("id", "e1", "source", "menu", "target", "boleto", "sourceHandle", "opt-boleto");
        var e2 = Map.<String, Object>of("id", "e2", "source", "menu", "target", "suporte", "sourceHandle", "opt-suporte");
        var e3 = edge("e3", "menu", "fb", true);

        var g = graph(List.of(menu, boleto, suporte, fallback), List.of(e1, e2, e3));

        var started = LocalRuntime.start(g, Map.of());
        assertThat(started.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(started.outputs()).extracting(Output::text).containsExactly("Escolha um atendimento:");
        assertThat(started.options()).extracting(Option::label).containsExactly("Segunda via", "Suporte técnico");

        var chosenBoleto = LocalRuntime.resume(g, started.state(), new Input("segunda via", null, Set.of()));
        assertThat(chosenBoleto.state().currentNodeId()).isEqualTo("boleto");
        assertThat(chosenBoleto.outputs()).extracting(Output::text)
                .containsExactly("Certo, vou emitir seu boleto.", "Informe seu CPF.");
        assertThat(chosenBoleto.options()).isEmpty();

        var chosenSuporte = LocalRuntime.resume(g, started.state(), new Input("2", null, Set.of()));
        assertThat(chosenSuporte.state().currentNodeId()).isEqualTo("suporte");
        assertThat(chosenSuporte.outputs()).extracting(Output::text).containsExactly("Descreva o problema.");

        var unmatched = LocalRuntime.resume(g, started.state(), new Input("texto aleatório", null, Set.of()));
        assertThat(unmatched.state().currentNodeId()).isEqualTo("fb");
        assertThat(unmatched.outputs()).extracting(Output::text).containsExactly("Opção não reconhecida.");
    }

    @Test void supportsGlobalVariablesWithDollarSyntaxComparisonsAndInterpolation() {
        var ask = start("ask", "question");
        data(ask).put("text", "Qual seu nome?");
        // Legacy scope "node" and "$"-prefixed variable name both write to global context.
        var capture = node("capture", "text", 0, 100, "boolean", "true");
        data(capture).put("variables", List.of(
                Map.of("name", "$nome", "value", "$input", "scope", "node"),
                Map.of("name", "$idade", "value", "21", "scope", "context"),
                Map.of("name", "$vip", "value", "true", "scope", "context"),
                Map.of("name", "$plano", "value", "pro", "scope", "context")
        ));
        var adult = node("adult", "text", 0, 200, "validation", "$idade >= 18");
        var checkNeg = node("checkNeg", "text", 0, 300, "validation", "!$bloqueado");
        var checkPlan = node("checkPlan", "text", 0, 400, "validation", "$plano == 'pro'");
        var checkVip = node("checkVip", "text", 0, 500, "validation", "$vip == true");
        var checkSame = node("checkSame", "question", 0, 600, "validation", "$nome == $esperado");
        data(checkSame).put("text", "Prazer, $nome! Seu plano $plano custa R$ 50.");

        var g = graph(
                List.of(ask, capture, adult, checkNeg, checkPlan, checkVip, checkSame),
                List.of(
                        edge("e1", "ask", "capture", false),
                        edge("e2", "capture", "adult", false),
                        edge("e3", "adult", "checkNeg", false),
                        edge("e4", "checkNeg", "checkPlan", false),
                        edge("e5", "checkPlan", "checkVip", false),
                        edge("e6", "checkVip", "checkSame", false)
                )
        );
        var started = LocalRuntime.start(g, Map.of("$esperado", "Maria"));
        var resumed = LocalRuntime.resume(g, started.state(), new Input("Maria", null, Set.of()));
        assertThat(resumed.state().currentNodeId()).isEqualTo("checkSame");
        assertThat(resumed.state().context()).containsEntry("nome", "Maria").containsEntry("esperado", "Maria");
        assertThat(resumed.outputs()).extracting(Output::text)
                .endsWith("Prazer, Maria! Seu plano pro custa R$ 50.");
    }

    @Test void interpolatesInitialGlobalVariableInStartNodeResponse() {
        var greeting = start("greeting", "question");
        data(greeting).put("text", "Olá $cliente");
        var doc = canvas(List.of(greeting), List.of());
        doc.put("variables", Map.of("$cliente", "José"));
        var started = LocalRuntime.start(LocalRuntime.compile(doc).graph(), Map.of());
        assertThat(started.outputs()).extracting(Output::text).containsExactly("Olá José");
    }

    @Test void supportsOpenNodesAccessibleFromAnyPointInTheFlow() {
        var root = start("root", "question");
        data(root).put("text", "Início");
        var step = node("step", "question", 0, 100, "intent", "boleto");
        data(step).put("text", "Informe seu CPF.");
        var localFb = node("localFb", "question", 0, 200, null, null);
        data(localFb).put("text", "Fallback local do passo.");
        var openCancel = node("openCancel", "question", 300, 0, "intent", "cancelamento");
        data(openCancel).put("isOpen", true);
        data(openCancel).put("text", "Cancelamento iniciado.");
        var openGlobalCatchAll = node("openAny", "question", 300, 200, null, null);
        data(openGlobalCatchAll).put("isOpen", true);
        data(openGlobalCatchAll).put("text", "Atendimento geral.");

        var g = graph(
                List.of(root, step, localFb, openCancel, openGlobalCatchAll),
                List.of(edge("e1", "root", "step", false), edge("e2", "step", "localFb", true))
        );

        // 1. From root, open node with #cancelamento is reachable without any edge
        var s0 = LocalRuntime.start(g, Map.of());
        var jumpedFromRoot = LocalRuntime.resume(g, s0.state(), new Input("quero cancelar", "cancelamento", Set.of()));
        assertThat(jumpedFromRoot.state().currentNodeId()).isEqualTo("openCancel");
        assertThat(jumpedFromRoot.outputs()).extracting(Output::text).containsExactly("Cancelamento iniciado.");

        // 2. Inside "step" (which has a local fallback), conditional open node wins over local fallback
        var atStep = LocalRuntime.resume(g, s0.state(), new Input("boleto", "boleto", Set.of()));
        assertThat(atStep.state().currentNodeId()).isEqualTo("step");
        var jumpedFromStep = LocalRuntime.resume(g, atStep.state(), new Input("cancelar", "cancelamento", Set.of()));
        assertThat(jumpedFromStep.state().currentNodeId()).isEqualTo("openCancel");

        // 3. Inside "step", unrecognized text still hits local fallback before unconditional open node
        var hitLocalFb = LocalRuntime.resume(g, atStep.state(), new Input("nada a ver", null, Set.of()));
        assertThat(hitLocalFb.state().currentNodeId()).isEqualTo("localFb");

        // 4. Inside leaf node "localFb" (no children), conditional open node is still reachable
        var jumpedFromLeaf = LocalRuntime.resume(g, hitLocalFb.state(), new Input("cancelar", "cancelamento", Set.of()));
        assertThat(jumpedFromLeaf.state().currentNodeId()).isEqualTo("openCancel");

        // 5. Inside leaf node "localFb", unrecognized text falls into unconditional open node
        var hitGlobalCatchAll = LocalRuntime.resume(g, hitLocalFb.state(), new Input("olá", null, Set.of()));
        assertThat(hitGlobalCatchAll.state().currentNodeId()).isEqualTo("openAny");
        assertThat(hitGlobalCatchAll.outputs()).extracting(Output::text).containsExactly("Atendimento geral.");
    }

    @Test void evaluatesSafeJavaScriptExpressionsInVariableAssignments() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", false);
        data(root).put("variables", List.of(
                Map.of("name", "$tentativas", "value", "$tentativas + 1", "scope", "context"),
                Map.of("name", "$desconto", "value", "$valor * 0.9", "scope", "context"),
                Map.of("name", "$nomeUpper", "value", "$nome.toUpperCase()", "scope", "context"),
                Map.of("name", "$status", "value", "$tentativas >= 3 ? 'alto' : 'normal'", "scope", "context")
        ));
        data(root).put("text", "$nomeUpper|$tentativas|$desconto|$status");
        var doc = new LinkedHashMap<>(canvas(List.of(root), List.of()));
        doc.put("variables", Map.of("tentativas", "2", "valor", 100, "nome", "rafael", "desconto", "", "nomeUpper", "", "status", ""));

        var compiled = LocalRuntime.compile(doc);
        assertThat(compiled.valid()).isTrue();
        var started = LocalRuntime.start(compiled.graph(), Map.of());
        assertThat(started.outputs()).extracting(Output::text)
                .containsExactly("RAFAEL|3|90|alto");
    }

    @Test void evaluatesCompoundEntryConditions() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", true);
        var vipBoleto = node("vipBoleto", "text", 200, 0, "validation", "(#segunda_via || #pagamento) && $tentativas < 3 && !$bloqueado");
        data(vipBoleto).put("text", "Boleto enviado!");
        var blocked = node("blocked", "text", 200, 100, "validation", "#segunda_via && $bloqueado");
        data(blocked).put("text", "Conta bloqueada.");
        var doc = new LinkedHashMap<>(canvas(List.of(root, vipBoleto, blocked), List.of(
                edge("e1", "root", "vipBoleto", false),
                edge("e2", "root", "blocked", false)
        )));
        doc.put("variables", Map.of("tentativas", 1, "bloqueado", false));

        var compiled = LocalRuntime.compile(doc);
        assertThat(compiled.valid()).isTrue();
        var started = LocalRuntime.start(compiled.graph(), Map.of());
        var resumed = LocalRuntime.resume(compiled.graph(), started.state(), new Input("quero pagar", "pagamento", Set.of()));
        assertThat(resumed.state().currentNodeId()).isEqualTo("vipBoleto");
        assertThat(resumed.outputs()).extracting(Output::text).containsExactly("Boleto enviado!");
    }

    @Test void rejectsExcessivelyNestedOrLongCompoundConditions() {
        var root = start("root", "text");
        String deep = "!".repeat(25) + "#intencao";
        var bad = node("bad", "text", 200, 0, "validation", deep);
        var compiled = LocalRuntime.compile(canvas(List.of(root, bad), List.of(edge("e1", "root", "bad", false))));
        assertThat(compiled.valid()).isFalse();
        assertThat(compiled.diagnostics()).extracting(Diagnostic::code).contains("UNSUPPORTED_CONDITION");
    }

    @Test void executesWebhookNodeInterpolatingContextAndMappingJsonResponse() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", true);
        data(root).put("text", "Informe seu CPF:");

        var hook = node("hook", "webhook", 200, 0, "boolean", "true");
        data(hook).put("text", "");
        data(hook).put("variables", List.of(Map.of("name", "$cpf", "value", "$input", "scope", "context")));
        data(hook).put("webhook", Map.of(
                "method", "POST",
                "url", "https://api.exemplo.com/v1/clientes/$cpf",
                "headers", List.of(Map.of("key", "Authorization", "value", "Bearer $token")),
                "body", "{\"cpf\":\"$cpf\"}",
                "statusVar", "$httpStatus",
                "responseMappings", List.of(
                        Map.of("jsonPath", "cliente.nome", "targetVar", "$clienteNome"),
                        Map.of("jsonPath", "faturas.0.valor", "targetVar", "$valorFatura")
                )
        ));

        var ok = node("ok", "text", 400, 0, "validation", "$httpStatus == 200");
        data(ok).put("text", "Olá $clienteNome, fatura de R$ $valorFatura.");
        var err = node("err", "text", 400, 120, "validation", "$httpStatus != 200");
        data(err).put("text", "Erro na consulta.");

        var doc = new LinkedHashMap<>(canvas(
                List.of(root, hook, ok, err),
                List.of(edge("e1", "root", "hook", false), edge("e2", "hook", "ok", false), edge("e3", "hook", "err", false))
        ));
        doc.put("variables", Map.of("token", "abc123", "cpf", "", "httpStatus", 0, "clienteNome", "", "valorFatura", ""));

        var compiled = LocalRuntime.compile(doc);
        assertThat(compiled.valid()).isTrue();

        var captured = new ArrayList<WebhookExecutor.Request>();
        WebhookExecutor stub = request -> {
            captured.add(request);
            return new WebhookExecutor.Response(200,
                    "{\"cliente\":{\"nome\":\"Maria\"},\"faturas\":[{\"valor\":149.9}]}", null);
        };

        var started = LocalRuntime.start(compiled.graph(), Map.of(), stub);
        var resumed = LocalRuntime.resume(compiled.graph(), started.state(), new Input("12345678900", null, Set.of()), stub);

        assertThat(captured).hasSize(1);
        assertThat(captured.getFirst().method()).isEqualTo("POST");
        assertThat(captured.getFirst().url()).isEqualTo("https://api.exemplo.com/v1/clientes/12345678900");
        assertThat(captured.getFirst().headers()).containsEntry("Authorization", "Bearer abc123");
        assertThat(captured.getFirst().body()).isEqualTo("{\"cpf\":\"12345678900\"}");

        assertThat(resumed.state().currentNodeId()).isEqualTo("ok");
        assertThat(resumed.state().context())
                .containsEntry("httpStatus", 200)
                .containsEntry("clienteNome", "Maria")
                .containsEntry("valorFatura", 149.9);
        assertThat(resumed.outputs()).extracting(Output::text)
                .containsExactly("Olá Maria, fatura de R$ 149.9.");
    }

    @Test void webhookHttpClientBlocksSsrfPrivateAndLocalAddresses() {
        var client = new WebhookHttpClient();
        for (String blockedUrl : List.of(
                "http://localhost:8080/api",
                "http://127.0.0.1/admin",
                "http://10.0.0.5/internal",
                "http://172.16.0.1/secret",
                "http://192.168.1.1/router",
                "http://169.254.169.254/latest/meta-data/",
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://mysql:3306/",
                "http://mongodb:27017/",
                "https://user:pass@api.exemplo.com/secret",
                "file:///etc/passwd"
        )) {
            var res = client.execute(new WebhookExecutor.Request("GET", blockedUrl, Map.of(), ""));
            assertThat(res.statusCode()).as("URL should be blocked: %s", blockedUrl).isZero();
            assertThat(res.error()).as("Error should be present for: %s", blockedUrl).isNotBlank();
        }
    }

    @Test void webhookEscapesJsonInjectionAndEnforcesPerTurnLimit() {
        var root = start("root", "text");
        data(root).put("waitForUserInput", true);
        var hook = node("hook", "webhook", 200, 0, "boolean", "true");
        data(hook).put("text", "");
        data(hook).put("variables", List.of(Map.of("name", "$cpf", "value", "$input", "scope", "context")));
        data(hook).put("webhook", Map.of(
                "method", "POST",
                "url", "https://api.exemplo.com/v1/clientes",
                "body", "{\"cpf\":\"$cpf\"}"
        ));
        var doc = new LinkedHashMap<>(canvas(List.of(root, hook), List.of(edge("e1", "root", "hook", false))));
        doc.put("variables", Map.of("cpf", ""));
        var captured = new ArrayList<WebhookExecutor.Request>();
        WebhookExecutor stub = req -> { captured.add(req); return new WebhookExecutor.Response(200, "{}", null); };
        var compiled = LocalRuntime.compile(doc);
        var started = LocalRuntime.start(compiled.graph(), Map.of(), stub);
        LocalRuntime.resume(compiled.graph(), started.state(), new Input("123\",\"admin\":true,\"x\":\"", null, Set.of()), stub);
        assertThat(captured).hasSize(1);
        assertThat(captured.getFirst().body()).isEqualTo("{\"cpf\":\"123\\\",\\\"admin\\\":true,\\\"x\\\":\\\"\"}");

        // Chain of 6 webhooks in a single turn must hit WEBHOOK_LIMIT_EXCEEDED
        var nodesList = new ArrayList<Map<String, Object>>();
        var edgesList = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 6; i++) {
            var w = i == 1 ? start("w1", "webhook") : node("w" + i, "webhook", i * 100, 0, "boolean", "true");
            data(w).put("text", "");
            data(w).put("webhook", Map.of("method", "GET", "url", "https://api.exemplo.com/step/" + i));
            nodesList.add(w);
            if (i > 1) edgesList.add(edge("ew" + i, "w" + (i - 1), "w" + i, false));
        }
        var chainCompiled = LocalRuntime.compile(canvas(nodesList, edgesList));
        var chainResult = LocalRuntime.start(chainCompiled.graph(), Map.of(), stub);
        assertThat(chainResult.state().mode()).isEqualTo(Mode.DIAGNOSTIC);
        assertThat(chainResult.diagnostics()).extracting(Diagnostic::code).containsExactly("WEBHOOK_LIMIT_EXCEEDED");
    }

    @Test void reaskRepeatsUpToLimitThenFallsBackAndMatchesOptionDirectly() {
        var root = start("root", "options");
        data(root).put("text", "Olá, estou falando com $nomeCompleto?");
        data(root).put("reaskMessage", "Não entendi. Gostaria de falar com $nomeCompleto, é você?");
        data(root).put("reaskMaxRetries", 2);
        data(root).put("outputs", List.of(
                Map.of("id", "opt-sim", "name", "Sim"),
                Map.of("id", "opt-nao", "name", "Não")
        ));
        var simNode = node("sim", "text", 200, 0, "boolean", "true");
        data(simNode).put("text", "Ótimo, vamos seguir!");
        var naoNode = node("nao", "text", 200, 100, "boolean", "true");
        data(naoNode).put("text", "Ok, pode desconsiderar.");
        var fbNode = node("fb", "text", 200, 200, "boolean", "true");
        data(fbNode).put("text", "Encerrando por tentativas excedidas.");

        var eSim = new LinkedHashMap<>(edge("e-sim", "root", "sim", false));
        eSim.put("sourceHandle", "opt-sim");
        var eNao = new LinkedHashMap<>(edge("e-nao", "root", "nao", false));
        eNao.put("sourceHandle", "opt-nao");
        var eFb = edge("e-fb", "root", "fb", true);

        var doc = new LinkedHashMap<>(canvas(List.of(root, simNode, naoNode, fbNode), List.of(eSim, eNao, eFb)));
        doc.put("variables", Map.of("nomeCompleto", "Maria"));
        var compiled = LocalRuntime.compile(doc);
        assertThat(compiled.valid()).isTrue();

        // Direct option match helper skips NLU for "Não" / "sim"
        assertThat(compiled.graph().matchesOptionOnNode("root", "Não")).isTrue();
        assertThat(compiled.graph().matchesOptionOnNode("root", "sim")).isTrue();
        assertThat(compiled.graph().matchesOptionOnNode("root", "qualquer coisa")).isFalse();

        var started = LocalRuntime.start(compiled.graph(), Map.of());
        assertThat(started.state().currentNodeId()).isEqualTo("root");
        assertThat(started.options()).hasSize(2);

        // 1st unrecognized turn -> re-ask #1, stays on root with options
        var r1 = LocalRuntime.resume(compiled.graph(), started.state(), new Input("como assim?", null, Set.of()));
        assertThat(r1.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(r1.state().currentNodeId()).isEqualTo("root");
        assertThat(r1.outputs()).extracting(Output::text).containsExactly("Não entendi. Gostaria de falar com Maria, é você?");
        assertThat(r1.options()).hasSize(2);

        // 2nd unrecognized turn -> re-ask #2, still on root
        var r2 = LocalRuntime.resume(compiled.graph(), r1.state(), new Input("nao sei", null, Set.of()));
        assertThat(r2.state().mode()).isEqualTo(Mode.WAITING);
        assertThat(r2.state().currentNodeId()).isEqualTo("root");

        // 3rd unrecognized turn -> retries exhausted -> follows Fallback edge
        var r3 = LocalRuntime.resume(compiled.graph(), r2.state(), new Input("hein", null, Set.of()));
        assertThat(r3.state().currentNodeId()).isEqualTo("fb");
        assertThat(r3.outputs()).extracting(Output::text).containsExactly("Encerrando por tentativas excedidas.");

        // Valid option click after 1st re-ask -> clears counter and follows "Não"
        var validAfterReask = LocalRuntime.resume(compiled.graph(), r1.state(), new Input("Não", null, Set.of()));
        assertThat(validAfterReask.state().currentNodeId()).isEqualTo("nao");
        assertThat(validAfterReask.outputs()).extracting(Output::text).containsExactly("Ok, pode desconsiderar.");
        assertThat(validAfterReask.state().context()).doesNotContainKey("__reask_count");
    }
}
