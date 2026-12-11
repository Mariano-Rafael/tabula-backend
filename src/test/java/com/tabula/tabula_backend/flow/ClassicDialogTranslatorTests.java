package com.tabula.tabula_backend.flow;

import com.tabula.tabula_backend.flow.service.*;

import java.util.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class ClassicDialogTranslatorTests {
    private final JsonMapper json = JsonMapper.builder().build();
    private final FlowJsonCodec codec = new FlowJsonCodec(json);
    private final ClassicDialogTranslator translator = new ClassicDialogTranslator(json, codec, new FlowDiagramProjector(json, codec));
    private static final String CANVAS = """
            {"schemaVersion":1,"nodes":[
              {"id":"a","type":"text","position":{"x":0,"y":0},"data":{"title":"Entrada","conditions":"welcome","text":"Olá"}},
              {"id":"b","type":"text","position":{"x":300,"y":0},"data":{"conditions":"true","text":"Fim"}}
            ],"edges":[{"id":"e","source":"a","target":"b"}],"variables":{"count":1},"viewport":{"x":0,"y":0,"zoom":1}}
            """;

    @Test
    void generatesDeterministicClassicDialogIdsTextConditionsSkipAndContext() {
        String converted = translator.exportSkill(CANVAS);
        assertThat(converted).isEqualTo(translator.exportSkill(CANVAS));
        var skill = json.readTree(converted);
        var nodes = skill.get("workspace").get("dialog_nodes");
        assertThat(nodes.size()).isEqualTo(2);
        assertThat(nodes.get(0).get("conditions").asText()).isEqualTo("welcome");
        assertThat(nodes.get(0).get("next_step").get("behavior").asText()).isEqualTo("skip_user_input");
        assertThat(nodes.get(0).get("context").get("count").asInt()).isEqualTo(1);
        assertThat(nodes.get(1).get("previous_sibling").asText()).isEqualTo(nodes.get(0).get("dialog_node").asText());
        assertThat(nodes.get(0).get("output").get("generic").get(0).get("values").get(0).get("text").asText()).isEqualTo("Olá");
    }

    @Test
    void importedWorkspaceKeepsUnknownDataAndAdditionalResponsesWhenFirstTextChanges() {
        var skill = new LinkedHashMap<String, Object>();
        skill.put("type", "dialog");
        skill.put("future", Map.of("kept", true));
        skill.put("workspace", Map.of("entities", List.of(), "intents", List.of(Map.of("intent", "hello", "examples", List.of())),
                "dialog_nodes", List.of(Map.of("dialog_node", "entry", "conditions", "welcome", "type", "standard", "future", 42,
                        "output", Map.of("custom", true, "generic", List.of(
                                Map.of("response_type", "text", "selection_policy", "random", "values", List.of(Map.of("text", "Old", "future", true), Map.of("text", "Alternative"))),
                                Map.of("response_type", "image", "source", "https://example.invalid/image")))))));
        String imported = translator.importSkill(skill);
        @SuppressWarnings("unchecked") var root = json.readValue(imported, Map.class);
        @SuppressWarnings("unchecked") var data = (Map<String, Object>) ((Map<?, ?>) ((List<?>) root.get("nodes")).getFirst()).get("data");
        data.put("text", "Changed");
        String published = translator.exportSkill(json.writeValueAsString(root));
        assertThat(published).contains("Changed", "Alternative", "selection_policy", "custom", "future", "image", "hello");
        assertThat(published).doesNotContain("\"text\":\"Old\"");
    }

    @Test
    void rejectsUnsupportedNodesAndInvalidStructuralRelations() {
        assertThatThrownBy(() -> translator.exportSkill(CANVAS.replace("\"type\":\"text\"", "\"type\":\"options\""))).isInstanceOf(FlowException.class);
        String parentCycle = CANVAS.replace("\"edges\":[{\"id\":\"e\",\"source\":\"a\",\"target\":\"b\"}]",
                "\"edges\":[{\"id\":\"e\",\"source\":\"a\",\"target\":\"b\",\"data\":{\"relation\":\"PARENT\"}},{\"id\":\"e2\",\"source\":\"b\",\"target\":\"a\",\"data\":{\"relation\":\"PARENT\"}}]");
        assertThatThrownBy(() -> translator.exportSkill(parentCycle)).isInstanceOf(FlowException.class);
    }

    @Test
    void structuredConditionsMapToClassicIbmSyntaxAndLabelBecomesTitle() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"a","type":"text","position":{"x":0,"y":0},"data":{"label":"Intencao","conditionType":"intent","conditionValue":"saudacao","text":"Oi"}},
                  {"id":"b","type":"text","position":{"x":300,"y":0},"data":{"label":"Entidade","conditionType":"entity","conditionValue":"cidade","text":"Cidade"}},
                  {"id":"c","type":"text","position":{"x":600,"y":0},"data":{"label":"Validacao","conditionType":"validation","conditionValue":"$cliente","text":"Ativo"}},
                  {"id":"d","type":"text","position":{"x":900,"y":0},"data":{"label":"Booleano","conditionType":"boolean","conditionValue":"false","text":"Nunca"}}
                ],"edges":[{"id":"e1","source":"a","target":"b"},{"id":"e2","source":"b","target":"c"},{"id":"e3","source":"c","target":"d"}],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var skill = json.readTree(translator.exportSkill(canvas));
        var nodes = skill.get("workspace").get("dialog_nodes");
        assertThat(nodes.get(0).get("conditions").asText()).isEqualTo("#saudacao");
        assertThat(nodes.get(1).get("conditions").asText()).isEqualTo("@cidade");
        assertThat(nodes.get(2).get("conditions").asText()).isEqualTo("$cliente");
        assertThat(nodes.get(3).get("conditions").asText()).isEqualTo("false");
        assertThat(nodes.get(0).get("title").asText()).isEqualTo("Intencao");
    }

    @Test
    void moduleGroupExportsAsFolderWithParentRelation() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"g","type":"group","position":{"x":0,"y":0},"data":{"label":"Modulo"}},
                  {"id":"a","type":"text","position":{"x":0,"y":0},"parentId":"g","data":{"label":"Filho","conditions":"true","text":"Olá"}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var skill = json.readTree(translator.exportSkill(canvas));
        var nodes = skill.get("workspace").get("dialog_nodes");
        assertThat(nodes.size()).isEqualTo(2);
        assertThat(nodes.get(0).get("type").asText()).isEqualTo("folder");
        assertThat(nodes.get(1).get("parent").asText()).isEqualTo(nodes.get(0).get("dialog_node").asText());
    }

    @Test
    void nodeVariablesArrayMapsOnlyContextScopeToContext() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"a","type":"text","position":{"x":0,"y":0},"data":{"title":"A","conditions":"true","text":"Olá","variables":[{"id":"v1","name":"cliente","value":"ativo","scope":"context"},{"id":"v2","name":"temp","value":"x","scope":"node"}]}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var node = json.readTree(translator.exportSkill(canvas)).get("workspace").get("dialog_nodes").get(0);
        assertThat(node.get("context").get("cliente").asText()).isEqualTo("ativo");
        assertThat(node.get("context").has("temp")).isFalse();
    }

    @Test
    void generativeNodeExportsAsStandardText() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"a","type":"generative","position":{"x":0,"y":0},"data":{"label":"Gen","conditions":"true","text":"Resposta generativa","generative":true}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var node = json.readTree(translator.exportSkill(canvas)).get("workspace").get("dialog_nodes").get(0);
        assertThat(node.get("type").asText()).isEqualTo("standard");
        assertThat(node.get("output").get("generic").get(0).get("values").get(0).get("text").asText()).isEqualTo("Resposta generativa");
    }

    @Test
    void questionNodeWaitsForUserInputWithoutNextStep() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"a","type":"question","position":{"x":0,"y":0},"data":{"label":"Pergunta","conditions":"true","text":"Qual seu nome?"}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var node = json.readTree(translator.exportSkill(canvas)).get("workspace").get("dialog_nodes").get(0);
        assertThat(node.has("next_step")).isFalse();
        assertThat(node.get("output").get("generic").get(0).get("values").get(0).get("text").asText()).isEqualTo("Qual seu nome?");
    }

    @Test
    void siblingsOrderByVerticalPositionTopToBottom() {
        String canvas = """
                {"schemaVersion":1,"nodes":[
                  {"id":"bottom","type":"standard","position":{"x":0,"y":300},"data":{"label":"Baixo","conditions":"true","text":"B"}},
                  {"id":"top","type":"standard","position":{"x":0,"y":100},"data":{"label":"Topo","conditions":"true","text":"A"}},
                  {"id":"middle","type":"standard","position":{"x":0,"y":200},"data":{"label":"Meio","conditions":"true","text":"M"}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """;
        var nodes = json.readTree(translator.exportSkill(canvas)).get("workspace").get("dialog_nodes");
        var byTitle = new HashMap<String, tools.jackson.databind.JsonNode>();
        for (var n : nodes) {
            byTitle.put(n.get("title").asText(), n);
        }
        assertThat(byTitle.get("Meio").get("previous_sibling").asText()).isEqualTo(byTitle.get("Topo").get("dialog_node").asText());
        assertThat(byTitle.get("Baixo").get("previous_sibling").asText()).isEqualTo(byTitle.get("Meio").get("dialog_node").asText());
        assertThat(byTitle.get("Topo").has("previous_sibling")).isFalse();
    }
}
