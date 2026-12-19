package com.tabula.tabula_backend.runtime.llm;

import com.tabula.tabula_backend.runtime.LocalRuntime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class GenerativeResponseService {
    private static final String SYSTEM_PROMPT = """
            Você é o assistente virtual de um fluxo de atendimento no Tabula.
            Gere uma resposta natural, educada, clara e objetiva em português brasileiro seguindo estritamente a instrução do nó.
            Regras:
            1. Não invente dados, preços, descontos, prazos ou links que não estejam na instrução ou nas variáveis de contexto.
            2. Responda diretamente ao usuário (sem explicar que você é uma IA ou repetir a instrução).
            3. Mantenha a resposta concisa (1 a 4 frases, salvo se a instrução pedir mais detalhes).
            """;

    private final LlmClient llm;

    public GenerativeResponseService(LlmClient llm) {
        this.llm = llm;
    }

    public LocalRuntime.Result resolve(LocalRuntime.Result result, String userText) {
        if (result == null || result.outputs().isEmpty() || !llm.isConfigured()) {
            return result;
        }
        boolean hasGenerative = result.outputs().stream().anyMatch(LocalRuntime.Output::generative);
        if (!hasGenerative) {
            return result;
        }
        List<LocalRuntime.Output> resolved = new ArrayList<>(result.outputs().size());
        Map<String, Object> context = result.state().context();
        for (LocalRuntime.Output output : result.outputs()) {
            if (!output.generative() || output.text() == null || output.text().isBlank()) {
                resolved.add(output);
                continue;
            }
            String userPrompt = buildPrompt(output.text(), userText, context);
            Optional<String> generated = llm.complete(SYSTEM_PROMPT, userPrompt, 0.4, 1024);
            resolved.add(new LocalRuntime.Output(output.nodeId(), generated.orElse(output.text()), true));
        }
        return new LocalRuntime.Result(
                result.state(),
                List.copyOf(resolved),
                result.visited(),
                result.diagnostics(),
                result.options()
        );
    }

    private static String buildPrompt(String instruction, String userText, Map<String, Object> context) {
        var sb = new StringBuilder();
        sb.append("Instrução do nó:\n").append(instruction.strip()).append("\n\n");
        if (userText != null && !userText.isBlank()) {
            sb.append("Última mensagem do usuário:\n\"").append(userText.strip()).append("\"\n\n");
        }
        if (context != null && !context.isEmpty()) {
            sb.append("Variáveis de contexto disponíveis:\n");
            int count = 0;
            for (var entry : context.entrySet()) {
                if (entry.getValue() == null) continue;
                sb.append("- $").append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
                if (++count >= 25) break;
            }
            sb.append('\n');
        }
        sb.append("Escreva a resposta final para o usuário:");
        return sb.toString();
    }
}
