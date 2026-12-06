package com.tabula.tabula_backend.integration;

import com.tabula.tabula_backend.integration.client.IbmNlpClient;
import com.tabula.tabula_backend.integration.service.IntegrationException;
import com.tabula.tabula_backend.integration.service.SentimentService;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SentimentServiceTests {
    @Mock
    private IbmNlpClient client;

    @Test
    void normalizesSentimentAndConfidence() {
        when(client.score("Olá")).thenReturn(Map.of("predictions",
                List.of(Map.of("fields", List.of("sentimento", "confianca"), "values", List.of(List.of("NEGATIVO", -0.8944))))));
        var result = new SentimentService(client).score("Olá");
        assertThat(result.sentiment()).isEqualTo("NEGATIVO");
        assertThat(result.confidence()).isEqualTo(-0.8944);
    }

    @Test
    void labelWithoutConfidenceYieldsNullConfidence() {
        when(client.score("Olá")).thenReturn(Map.of("predictions",
                List.of(Map.of("values", List.of(List.of("NEUTRO"))))));
        var result = new SentimentService(client).score("Olá");
        assertThat(result.sentiment()).isEqualTo("NEUTRO");
        assertThat(result.confidence()).isNull();
    }

    @Test
    void malformedPredictionsAreRejected() {
        when(client.score("Olá")).thenReturn(Map.of("predictions", List.of()));
        assertThatThrownBy(() -> new SentimentService(client).score("Olá"))
                .isInstanceOfSatisfying(IntegrationException.class,
                        ex -> assertThat(ex.code()).isEqualTo("NLP_INVALID_RESPONSE"));
    }
}
