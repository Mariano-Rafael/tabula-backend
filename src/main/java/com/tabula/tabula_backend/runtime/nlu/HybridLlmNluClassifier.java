package com.tabula.tabula_backend.runtime.nlu;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Intent;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Library;
import com.tabula.tabula_backend.runtime.llm.LlmClient;
import com.tabula.tabula_backend.runtime.llm.LlmProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Hybrid NLU decorator: runs the fast local classifier (ONNX or lexical) first,
 * and consults the configured LLM only when the local classifier falls in the gray zone
 * (no intent above threshold, but candidate similarity >= nluMinScore).
 */
public class HybridLlmNluClassifier implements NluClassifier {
    private static final String SYSTEM_PROMPT = """
            Você é um classificador estrito de intenções (NLU) para um chatbot em português.
            Sua tarefa é decidir se a mensagem do usuário corresponde claramente a UMA das intenções candidatas listadas.
            Regras obrigatórias:
            1. Responda APENAS com um objeto JSON válido no formato {"intent":"nome_exato_ou_null","confidence":0.00}.
            2. Use APENAS um nome exato da lista de intenções fornecida, ou null se nenhuma intenção corresponder claramente.
            3. Se a mensagem for apenas um nome de cidade, dado isolado, ruído ou fora de escopo, retorne {"intent":null,"confidence":0.0}.
            4. Só retorne confidence >= 0.80 quando tiver alta certeza de que a intenção realmente corresponde à frase do usuário.
            """;

    private final NluClassifier primary;
    private final LlmClient llm;
    private final LlmProperties properties;
    private final ObjectMapper mapper;

    public HybridLlmNluClassifier(NluClassifier primary, LlmClient llm, LlmProperties properties, ObjectMapper mapper) {
        this.primary = primary;
        this.llm = llm;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Override
    public Recognition classify(String projectId, String text, Library library, long libraryRevision) {
        Recognition base = primary.classify(projectId, text, library, libraryRevision);
        if (base.intent() != null || text == null || text.isBlank()
                || library == null || library.intents() == null || library.intents().isEmpty()
                || !properties.isNluFallbackEnabled() || !llm.isConfigured()) {
            return base;
        }

        List<Intent> shortlisted = shortlistIntents(base, library);
        if (shortlisted.isEmpty()) {
            return base;
        }

        String userPrompt = buildPrompt(text, shortlisted);
        Optional<String> raw = llm.complete(SYSTEM_PROMPT, userPrompt, 0.0, 512);
        if (raw.isEmpty()) {
            return base;
        }

        return parseDecision(raw.get(), shortlisted, base).orElse(base);
    }

    @Override
    public String providerName() {
        return llm.isConfigured() && properties.isNluFallbackEnabled()
                ? primary.providerName() + "+llm"
                : primary.providerName();
    }

    private List<Intent> shortlistIntents(Recognition base, Library library) {
        int limit = properties.getNluMaxCandidates();
        Map<String, Intent> byName = new LinkedHashMap<>();
        for (Intent intent : library.intents()) {
            if (intent != null && intent.name() != null && !intent.name().isBlank()) {
                byName.put(intent.name(), intent);
            }
        }
        if (byName.isEmpty()) {
            return List.of();
        }

        List<Intent> selected = new ArrayList<>();
        if (!base.candidates().isEmpty()) {
            double topScore = base.candidates().getFirst().score();
            if (topScore < properties.getNluMinScore()) {
                return List.of();
            }
            for (Candidate candidate : base.candidates()) {
                Intent intent = byName.get(candidate.intent());
                if (intent != null) {
                    selected.add(intent);
                    if (selected.size() >= limit) {
                        break;
                    }
                }
            }
            return selected;
        }

        // Lexical fallback when 0 lexical tokens overlapped: still allow LLM to evaluate up to `limit` intents.
        if ("lexical".equalsIgnoreCase(primary.providerName())) {
            for (Intent intent : byName.values()) {
                selected.add(intent);
                if (selected.size() >= limit) {
                    break;
                }
            }
        }
        return selected;
    }

    private static String buildPrompt(String text, List<Intent> intents) {
        var sb = new StringBuilder();
        sb.append("Intenções candidatas:\n");
        for (Intent intent : intents) {
            sb.append("- ").append(intent.name());
            if (intent.examples() != null && !intent.examples().isEmpty()) {
                sb.append(" (exemplos: ");
                int shown = Math.min(3, intent.examples().size());
                for (int i = 0; i < shown; i++) {
                    if (i > 0) sb.append("; ");
                    sb.append('"').append(intent.examples().get(i)).append('"');
                }
                sb.append(')');
            }
            sb.append('\n');
        }
        sb.append("\nMensagem do usuário: \"").append(text.strip()).append("\"\n");
        sb.append("Responda apenas com o JSON.");
        return sb.toString();
    }

    private Optional<Recognition> parseDecision(String raw, List<Intent> allowed, Recognition base) {
        try {
            String cleaned = extractJsonObject(raw);
            if (cleaned == null) {
                return Optional.empty();
            }
            JsonNode node = mapper.readTree(cleaned);
            JsonNode intentNode = node.get("intent");
            if (intentNode == null || intentNode.isNull()) {
                return Optional.empty();
            }
            String chosen = intentNode.asString("").strip();
            if (chosen.isBlank() || "null".equalsIgnoreCase(chosen)) {
                return Optional.empty();
            }
            if (chosen.startsWith("#")) {
                chosen = chosen.substring(1);
            }
            String matchedName = null;
            for (Intent item : allowed) {
                if (item.name().equalsIgnoreCase(chosen)) {
                    matchedName = item.name();
                    break;
                }
            }
            if (matchedName == null) {
                return Optional.empty();
            }
            double confidence = node.path("confidence").asDouble(0.0);
            if (!Double.isFinite(confidence)) {
                return Optional.empty();
            }
            confidence = Math.max(0.0, Math.min(1.0, confidence));
            if (confidence < properties.getNluConfidenceThreshold()) {
                return Optional.empty();
            }
            double rounded = Math.round(confidence * 10000.0) / 10000.0;
            String provider = base.provider() + "+llm";
            return Optional.of(new Recognition(
                    matchedName,
                    rounded,
                    base.entities(),
                    base.matchedEntities(),
                    base.candidates(),
                    provider.toLowerCase(Locale.ROOT),
                    base.libraryRevision()
            ));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static String extractJsonObject(String raw) {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return raw.substring(start, end + 1);
    }
}
