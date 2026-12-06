package com.tabula.tabula_backend.integration.service;

import com.tabula.tabula_backend.integration.client.IbmNlpClient;
import com.tabula.tabula_backend.integration.dto.SentimentDtos.SentimentView;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SentimentService {
    private final IbmNlpClient client;

    public SentimentService(IbmNlpClient client) {
        this.client = client;
    }

    public SentimentView score(String text) {
        return normalize(client.score(text));
    }

    /**
     * Extracts a normalized result from the deployment response, whose shape is
     * {@code predictions[0].values[0] = [sentimento, confianca]}.
     */
    private SentimentView normalize(Map<String, Object> response) {
        Object predictions = response.get("predictions");
        if (!(predictions instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> first)) {
            throw invalid();
        }
        Object values = first.get("values");
        if (!(values instanceof List<?> valueList) || valueList.isEmpty() || !(valueList.get(0) instanceof List<?> row)
                || row.isEmpty() || !(row.get(0) instanceof String sentiment)) {
            throw invalid();
        }
        Double confidence = row.size() > 1 && row.get(1) instanceof Number number ? number.doubleValue() : null;
        return new SentimentView(sentiment, confidence);
    }

    private static IntegrationException invalid() {
        return new IntegrationException(HttpStatus.BAD_GATEWAY, "NLP_INVALID_RESPONSE", "Resposta IBM de sentimento inválida.");
    }
}
