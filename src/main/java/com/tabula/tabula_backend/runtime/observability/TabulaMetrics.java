package com.tabula.tabula_backend.runtime.observability;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Custom Micrometer metrics exported to Prometheus (/actuator/prometheus) for Tabula runtime observability.
 */
@Component
public class TabulaMetrics {
    private final MeterRegistry registry;

    public TabulaMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordNluTurn(String provider, boolean matched, long durationNanos) {
        if (registry == null) return;
        String safeProvider = provider == null || provider.isBlank() ? "unknown" : provider;
        String outcome = matched ? "matched" : "fallback";
        registry.counter("tabula_runtime_turns_total", "provider", safeProvider, "outcome", outcome).increment();
        registry.timer("tabula_runtime_nlu_duration", "provider", safeProvider)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    public void recordLlmCall(String model, String status, long durationNanos) {
        if (registry == null) return;
        String safeModel = model == null || model.isBlank() ? "unknown" : model;
        String safeStatus = status == null || status.isBlank() ? "unknown" : status;
        registry.counter("tabula_runtime_llm_calls_total", "model", safeModel, "status", safeStatus).increment();
        registry.timer("tabula_runtime_llm_duration", "model", safeModel, "status", safeStatus)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    public void recordWebhookCall(String method, String status, long durationNanos) {
        if (registry == null) return;
        String safeMethod = method == null || method.isBlank() ? "GET" : method;
        String safeStatus = status == null || status.isBlank() ? "unknown" : status;
        registry.counter("tabula_runtime_webhook_calls_total", "method", safeMethod, "status", safeStatus).increment();
        registry.timer("tabula_runtime_webhook_duration", "method", safeMethod, "status", safeStatus)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }
}
