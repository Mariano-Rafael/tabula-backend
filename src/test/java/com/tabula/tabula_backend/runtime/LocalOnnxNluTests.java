package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.runtime.nlu.OnnxEmbeddingNluClassifier;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in test against the real local ONNX model downloaded via scripts/download-nlu-model.ps1.
 * Run with: .\mvnw.cmd test -Dtest=LocalOnnxNluTests -Dtabula.nlu.onnx.verify=true
 */
@EnabledIfSystemProperty(named = "tabula.nlu.onnx.verify", matches = "true")
class LocalOnnxNluTests {
    private static final Library LIBRARY = new Library(
            List.of(
                    new Intent("segunda_via", List.of("Quero a segunda via do boleto", "Preciso de outro boleto para pagar", "Pode reemitir minha fatura", "Me envia a fatura desse mês")),
                    new Intent("cancelamento", List.of("Quero cancelar meu plano", "Desejo encerrar minha assinatura", "Não quero mais continuar com o serviço")),
                    new Intent("suporte", List.of("Meu sistema está com erro", "Preciso de ajuda técnica", "O aplicativo parou de funcionar")),
                    new Intent("irritado", List.of("Estou muito irritado com esse atendimento", "Que absurdo, isso é uma falta de respeito", "Estou furioso, nada funciona", "Péssimo serviço, estou cansado disso"))
            ),
            List.of(
                    new Entity("cidade", List.of(new EntityValue("São Paulo", List.of("SP"))))
            )
    );

    @Test
    void recognizesPortugueseParaphrasesAndRejectsOutOfScope() {
        Path modelDir = Path.of(System.getProperty("tabula.nlu.onnx.dir", "models/paraphrase-multilingual-MiniLM-L12-v2"));
        try (var classifier = new OnnxEmbeddingNluClassifier(
                modelDir.resolve("model_quantized.onnx"),
                modelDir.resolve("tokenizer.json"),
                "", "", 0.80, 0.05
        )) {
            long startWarm = System.nanoTime();
            var paraphrase = classifier.classify("proj-1", "Quero a segunda via do meu boleto", LIBRARY, 1);
            long warmMs = (System.nanoTime() - startWarm) / 1_000_000;

            long startCached = System.nanoTime();
            var cancel = classifier.classify("proj-1", "Não quero mais continuar com o serviço, pode encerrar", LIBRARY, 1);
            long cachedMs = (System.nanoTime() - startCached) / 1_000_000;

            var cityName = classifier.classify("proj-1", "São José dos Pinhais", LIBRARY, 1);
            var outOfScope = classifier.classify("proj-1", "Qual a receita de bolo de cenoura com chocolate?", LIBRARY, 1);

            System.out.printf("Paráfrase (1ª chamada c/ cache build %dms): %s%n", warmMs, paraphrase);
            System.out.printf("Cancelamento (cache quente %dms): %s%n", cachedMs, cancel);
            System.out.printf("Cidade fora de escopo (São José dos Pinhais): %s%n", cityName);
            System.out.printf("Fora de escopo: %s%n", outOfScope);

            assertThat(paraphrase.intent()).isEqualTo("segunda_via");
            assertThat(cancel.intent()).isEqualTo("cancelamento");
            assertThat(cityName.intent()).isNull();
            assertThat(outOfScope.intent()).isNull();
        }
    }
}
