package com.tabula.tabula_backend.runtime.nlu;

import java.nio.file.Path;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RuntimeNluConfig {
    @Bean
    NluClassifier nluClassifier(
            @Value("${app.runtime.nlu.provider:onnx}") String provider,
            @Value("${app.runtime.nlu.onnx.model-dir:./models/paraphrase-multilingual-MiniLM-L12-v2}") String modelDir,
            @Value("${app.runtime.nlu.onnx.model-file:model_quantized.onnx}") String modelFile,
            @Value("${app.runtime.nlu.onnx.tokenizer-file:tokenizer.json}") String tokenizerFile,
            @Value("${app.runtime.nlu.onnx.query-prefix:}") String queryPrefix,
            @Value("${app.runtime.nlu.onnx.example-prefix:}") String examplePrefix,
            @Value("${app.runtime.nlu.onnx.threshold:0.80}") double onnxThreshold,
            @Value("${app.runtime.nlu.onnx.min-margin:0.05}") double onnxMinMargin,
            @Value("${app.runtime.nlu.lexical.threshold:0.35}") double lexicalThreshold,
            @Value("${app.runtime.nlu.lexical.min-margin:0.05}") double lexicalMinMargin
    ) {
        String normalized = provider == null ? "onnx" : provider.strip().toLowerCase(Locale.ROOT);
        if ("lexical".equals(normalized)) {
            return new LexicalNluClassifier(lexicalThreshold, lexicalMinMargin);
        }
        if ("onnx".equals(normalized)) {
            Path dir = Path.of(modelDir);
            return new OnnxEmbeddingNluClassifier(
                    dir.resolve(modelFile),
                    dir.resolve(tokenizerFile),
                    queryPrefix,
                    examplePrefix,
                    onnxThreshold,
                    onnxMinMargin
            );
        }
        throw new IllegalArgumentException("Provedor NLU desconhecido: " + provider);
    }
}
