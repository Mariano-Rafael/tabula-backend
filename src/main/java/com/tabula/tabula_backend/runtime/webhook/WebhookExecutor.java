package com.tabula.tabula_backend.runtime.webhook;

import java.util.Map;

@FunctionalInterface
public interface WebhookExecutor {
    record Request(String method, String url, Map<String, String> headers, String body) {}

    record Response(int statusCode, String body, String error) {
        public boolean ok() {
            return error == null && statusCode >= 200 && statusCode < 300;
        }
    }

    Response execute(Request request);
}
