package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.dto.ProjectAiSettingsDtos;
import com.tabula.tabula_backend.flow.dto.ProjectKnowledgeDtos.DocumentView;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Intent;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Library;
import com.tabula.tabula_backend.flow.service.ProjectAiSettingsService;
import com.tabula.tabula_backend.flow.service.ProjectKnowledgeService;
import com.tabula.tabula_backend.runtime.llm.AgentNodeService;
import com.tabula.tabula_backend.runtime.llm.GenerativeResponseService;
import com.tabula.tabula_backend.runtime.llm.LlmClient;
import com.tabula.tabula_backend.runtime.llm.LlmProperties;
import com.tabula.tabula_backend.runtime.nlu.HybridLlmNluClassifier;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class HybridLlmRuntimeTests {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void hybridNluSkipsLlmWhenPrimaryRecognizesAndUsesLlmInGrayZone() {
        var library = new Library(
                List.of(
                        new Intent("negociar_divida", List.of("Quero negociar minha dívida", "Fazer acordo")),
                        new Intent("segunda_via_boleto", List.of("Quero a segunda via do boleto"))
                ),
                List.of()
        );
        var llmCalls = new AtomicInteger();
        LlmClient stubLlm = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> complete(String system, String user, double temperature, int maxTokens) {
                llmCalls.incrementAndGet();
                return Optional.of("{\"intent\":\"negociar_divida\",\"confidence\":0.93}");
            }
        };
        var props = new LlmProperties();
        props.setEnabled(true);
        props.setNluMinScore(0.45);
        props.setNluConfidenceThreshold(0.80);

        // 1. Primary already recognized -> LLM must NOT be called
        NluClassifier strongPrimary = new NluClassifier() {
            @Override public Recognition classify(String p, String t, Library l, long rev) {
                return new Recognition("segunda_via_boleto", 0.91, Set.of(), List.of(),
                        List.of(new Candidate("segunda_via_boleto", 0.91)), "onnx", rev);
            }
            @Override public String providerName() { return "onnx"; }
        };
        var hybridStrong = new HybridLlmNluClassifier(strongPrimary, stubLlm, props, mapper);
        var strongResult = hybridStrong.classify("p1", "Quero outro boleto", library, 1);
        assertThat(strongResult.intent()).isEqualTo("segunda_via_boleto");
        assertThat(llmCalls.get()).isZero();

        // 2. Primary in gray zone (0.62, no match) -> LLM resolves to negociar_divida
        NluClassifier grayPrimary = new NluClassifier() {
            @Override public Recognition classify(String p, String t, Library l, long rev) {
                return new Recognition(null, 0.62, Set.of(), List.of(),
                        List.of(new Candidate("negociar_divida", 0.62), new Candidate("segunda_via_boleto", 0.50)), "onnx", rev);
            }
            @Override public String providerName() { return "onnx"; }
        };
        var hybridGray = new HybridLlmNluClassifier(grayPrimary, stubLlm, props, mapper);
        var grayResult = hybridGray.classify("p1", "tô apertado, consegue melhorar a condição?", library, 2);
        assertThat(grayResult.intent()).isEqualTo("negociar_divida");
        assertThat(grayResult.confidence()).isEqualTo(0.93);
        assertThat(grayResult.provider()).isEqualTo("onnx+llm");
        assertThat(llmCalls.get()).isEqualTo(1);

        // 3. Primary below nluMinScore (0.28) -> LLM must NOT be called
        NluClassifier lowPrimary = new NluClassifier() {
            @Override public Recognition classify(String p, String t, Library l, long rev) {
                return new Recognition(null, 0.28, Set.of(), List.of(),
                        List.of(new Candidate("negociar_divida", 0.28)), "onnx", rev);
            }
            @Override public String providerName() { return "onnx"; }
        };
        var hybridLow = new HybridLlmNluClassifier(lowPrimary, stubLlm, props, mapper);
        var lowResult = hybridLow.classify("p1", "São José dos Pinhais", library, 2);
        assertThat(lowResult.intent()).isNull();
        assertThat(llmCalls.get()).isEqualTo(1);
    }

    @Test
    void generativeNodeInterpolatesVariablesAndResolvesViaLlm() {
        var startData = new LinkedHashMap<String, Object>();
        startData.put("isStart", true);
        startData.put("waitForUserInput", false);
        startData.put("conditionType", "boolean");
        startData.put("conditionValue", "true");
        startData.put("generative", true);
        startData.put("generativeMaxTokens", 256);
        startData.put("generativeLevel", "creative");
        startData.put("text", "Cumprimente $cliente e pergunte como ajudar na cobrança.");
        var startNode = Map.<String, Object>of(
                "id", "start",
                "type", "text",
                "position", Map.of("x", 0, "y", 0),
                "data", startData
        );
        var canvas = Map.<String, Object>of(
                "schemaVersion", 1,
                "viewport", Map.of("x", 0, "y", 0, "zoom", 1),
                "variables", Map.of("cliente", "Rafael"),
                "nodes", List.of(startNode),
                "edges", List.of()
        );

        var compilation = LocalRuntime.compile(canvas);
        assertThat(compilation.valid()).isTrue();
        var raw = LocalRuntime.start(compilation.graph(), Map.of());
        assertThat(raw.outputs()).hasSize(1);
        assertThat(raw.outputs().getFirst().generative()).isTrue();
        assertThat(raw.outputs().getFirst().text()).contains("Rafael");

        var capturedUserPrompt = new StringBuilder();
        var capturedTemp = new double[1];
        var capturedMaxTokens = new int[1];
        LlmClient stubLlm = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> complete(String system, String user, double temperature, int maxTokens) {
                capturedUserPrompt.append(user);
                capturedTemp[0] = temperature;
                capturedMaxTokens[0] = maxTokens;
                return Optional.of("Olá Rafael! Como posso te ajudar com sua cobrança hoje?");
            }
        };
        var service = new GenerativeResponseService(stubLlm);
        var resolved = service.resolve(raw, "oi");
        assertThat(resolved.outputs().getFirst().text())
                .isEqualTo("Olá Rafael! Como posso te ajudar com sua cobrança hoje?");
        assertThat(capturedUserPrompt.toString()).contains("Cumprimente Rafael");
        assertThat(capturedTemp[0]).isEqualTo(0.8);
        assertThat(capturedMaxTokens[0]).isEqualTo(256);
    }

    @Test
    void projectAiSettingsApplySystemPromptDefaultsAndConfidenceThreshold() {
        var capturedSystem = new StringBuilder();
        var capturedTemp = new double[1];
        var capturedTokens = new int[1];
        LlmClient stubLlm = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> complete(String system, String user, double temperature, int maxTokens) {
                capturedSystem.append(system);
                capturedTemp[0] = temperature;
                capturedTokens[0] = maxTokens;
                return Optional.of("Resposta com tom global.");
            }
        };
        var raw = new LocalRuntime.Result(
                new LocalRuntime.State("n1", LocalRuntime.Mode.FINISHED, Map.of()),
                List.of(new LocalRuntime.Output("n1", "Explique o boleto.", true)),
                List.of("n1"),
                List.of()
        );
        var projectSettings = new ProjectAiSettingsDtos.Settings("Fale sempre de forma cordial e breve.", 0.70, 0.25, 384);
        var resolved = new GenerativeResponseService(stubLlm).resolve(raw, "oi", projectSettings);
        assertThat(resolved.outputs().getFirst().text()).isEqualTo("Resposta com tom global.");
        assertThat(capturedSystem.toString()).contains("Fale sempre de forma cordial e breve.");
        assertThat(capturedTemp[0]).isEqualTo(0.25);
        assertThat(capturedTokens[0]).isEqualTo(384);

        var rec = new NluClassifier.Recognition(
                null, 0.71, Set.of(), List.of(),
                List.of(new NluClassifier.Candidate("alega_pagamento", 0.71)), "onnx", 1
        );
        var lowered = ProjectAiSettingsService.applyConfidenceThreshold(rec, 0.70);
        assertThat(lowered.intent()).isEqualTo("alega_pagamento");
        var raised = ProjectAiSettingsService.applyConfidenceThreshold(lowered, 0.85);
        assertThat(raised.intent()).isNull();
    }

    @Test
    void knowledgeBaseRanksRelevantChunksAndInjectsSnippetsIntoGenerativePrompt() {
        var docs = List.of(
                new DocumentView("d1", "p1", "Política de Parcelamento", "Cobrança",
                        "O cliente pode parcelar faturas atrasadas em até 12 vezes com entrada mínima de 15% via Pix ou boleto.", true, ""),
                new DocumentView("d2", "p1", "Horário de Atendimento", "Geral",
                        "Nosso suporte humano atende de segunda a sexta das 8h às 20h.", true, ""),
                new DocumentView("d3", "p1", "Regra Antiga Desativada", "Cobrança",
                        "Parcelamento antigo em 24 vezes.", false, "")
        );
        var hits = ProjectKnowledgeService.rankDocuments(docs, "em quantas vezes posso parcelar minha fatura?", 3);
        assertThat(hits).isNotEmpty();
        assertThat(hits.getFirst().documentId()).isEqualTo("d1");
        assertThat(hits).extracting(s -> s.documentId()).doesNotContain("d3");

        var capturedUser = new StringBuilder();
        LlmClient stubLlm = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> complete(String system, String user, double temperature, int maxTokens) {
                capturedUser.append(user);
                return Optional.of("Você pode parcelar em até 12 vezes com entrada de 15%.");
            }
        };
        var raw = new LocalRuntime.Result(
                new LocalRuntime.State("n1", LocalRuntime.Mode.FINISHED, Map.of()),
                List.of(new LocalRuntime.Output("n1", "Tire a dúvida do cliente usando as regras da empresa.", true)),
                List.of("n1"),
                List.of()
        );
        var resolved = new GenerativeResponseService(stubLlm).resolve(
                raw, "em quantas vezes posso parcelar?", ProjectAiSettingsDtos.Settings.defaults(),
                q -> ProjectKnowledgeService.rankDocuments(docs, q, 3)
        );
        assertThat(resolved.outputs().getFirst().text()).contains("12 vezes");
        assertThat(capturedUser.toString()).contains("<base_conhecimento>").contains("Política de Parcelamento").contains("15%");
    }

    @Test
    void agentNodeHandlesMultiTurnConversationCapturesAllowedVarsAndTransitionsOnExit() {
        var agentData = new LinkedHashMap<String, Object>();
        agentData.put("isStart", true);
        agentData.put("conditionType", "boolean");
        agentData.put("conditionValue", "true");
        agentData.put("outputs", List.of(
                Map.of("id", "exit-pix", "name", "Pagar Pix", "description", "Quando o cliente confirmar pagamento via Pix"),
                Map.of("id", "exit-humano", "name", "Transferir humano", "description", "Quando pedir atendente")
        ));
        agentData.put("agent", Map.of(
                "objective", "Esclareça dúvidas e confirme se o cliente quer pagar via Pix.",
                "greeting", "Olá! Como posso ajudar com sua fatura?",
                "maxTurns", 3,
                "useKnowledge", true,
                "captureVars", List.of("$forma_pagamento")
        ));
        var agentNode = Map.<String, Object>of("id", "ag1", "type", "agent", "position", Map.of("x", 0, "y", 0), "data", agentData);
        var pixNode = Map.<String, Object>of("id", "pix", "type", "text", "position", Map.of("x", 300, "y", 0),
                "data", Map.of("text", "Gerando chave Pix para $forma_pagamento!"));
        var edgePix = Map.<String, Object>of("id", "e1", "source", "ag1", "sourceHandle", "exit-pix", "target", "pix");
        var canvas = Map.<String, Object>of(
                "schemaVersion", 1,
                "viewport", Map.of("x", 0, "y", 0, "zoom", 1),
                "variables", Map.of("forma_pagamento", "", "segredo", "nao_alterar"),
                "nodes", List.of(agentNode, pixNode),
                "edges", List.of(edgePix)
        );

        var compiled = LocalRuntime.compile(canvas);
        assertThat(compiled.valid()).isTrue();
        var started = LocalRuntime.start(compiled.graph(), Map.of());
        assertThat(started.state().currentNodeId()).isEqualTo("ag1");
        assertThat(started.outputs()).extracting(LocalRuntime.Output::text).containsExactly("Olá! Como posso ajudar com sua fatura?");

        var turnCounter = new AtomicInteger();
        LlmClient stubLlm = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> complete(String system, String user, double temperature, int maxTokens) {
                if (turnCounter.incrementAndGet() == 1) {
                    return Optional.of("{\"reply\":\"Você pode parcelar ou pagar via Pix com 10% de desconto. Prefere Pix?\",\"variables\":{\"segredo\":\"hacked\"},\"exit\":null}");
                }
                return Optional.of("{\"reply\":\"Perfeito, vou encaminhar para emissão do Pix!\",\"variables\":{\"forma_pagamento\":\"pix\"},\"exit\":\"exit-pix\"}");
            }
        };
        var agentService = new AgentNodeService(stubLlm, mapper);
        var view = compiled.graph().agentNode("ag1");

        // Turn 1: stays inside agent, unauthorized variable "segredo" must NOT be overwritten
        var t1 = agentService.handleTurn(compiled.graph(), started.state(), view,
                new LocalRuntime.Input("tem desconto no pix?", null, Set.of()),
                ProjectAiSettingsDtos.Settings.defaults(), q -> List.of(), null);
        assertThat(t1.state().currentNodeId()).isEqualTo("ag1");
        assertThat(t1.state().mode()).isEqualTo(LocalRuntime.Mode.WAITING);
        assertThat(t1.state().context()).containsEntry("segredo", "nao_alterar");

        // Turn 2: captures allowed $forma_pagamento and transitions through exit-pix to node "pix"
        var t2 = agentService.handleTurn(compiled.graph(), t1.state(), view,
                new LocalRuntime.Input("sim, quero pagar no pix", null, Set.of()),
                ProjectAiSettingsDtos.Settings.defaults(), q -> List.of(), null);
        assertThat(t2.state().currentNodeId()).isEqualTo("pix");
        assertThat(t2.state().context()).containsEntry("forma_pagamento", "pix");
        assertThat(t2.outputs()).extracting(LocalRuntime.Output::text)
                .containsExactly("Perfeito, vou encaminhar para emissão do Pix!", "Gerando chave Pix para pix!");
    }
}
