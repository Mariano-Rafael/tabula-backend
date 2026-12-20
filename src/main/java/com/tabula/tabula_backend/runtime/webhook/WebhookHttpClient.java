package com.tabula.tabula_backend.runtime.webhook;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * SSRF-hardened HTTP client for executing flow Webhook nodes.
 */
@Service
public class WebhookHttpClient implements WebhookExecutor {
    private static final Logger log = LoggerFactory.getLogger(WebhookHttpClient.class);
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> BLOCKED_HEADERS = Set.of("host", "content-length", "transfer-encoding", "connection", "upgrade");

    private final HttpClient http;

    public WebhookHttpClient() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public Response execute(Request request) {
        if (request == null || request.url() == null || request.url().isBlank()) {
            return new Response(0, "", "URL vazia.");
        }
        String method = request.method() == null ? "GET" : request.method().strip().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            return new Response(0, "", "Método HTTP não permitido: " + method);
        }
        URI uri;
        try {
            uri = URI.create(request.url().strip());
        } catch (IllegalArgumentException ex) {
            return new Response(0, "", "URL inválida.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return new Response(0, "", "Apenas URLs http:// ou https:// são permitidas.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return new Response(0, "", "Host inválido na URL.");
        }
        if (!isSafePublicHost(host)) {
            log.warn("Blocked SSRF webhook attempt to host={}", host);
            return new Response(0, "", "Destino bloqueado por política de segurança (rede interna/privada).");
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "Tabula-Webhook/1.0")
                    .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.8");

            boolean hasContentType = false;
            if (request.headers() != null) {
                for (Map.Entry<String, String> entry : request.headers().entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    String key = entry.getKey().strip();
                    if (key.isEmpty() || BLOCKED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) continue;
                    if ("content-type".equalsIgnoreCase(key)) hasContentType = true;
                    builder.header(key, entry.getValue());
                }
            }

            if (Set.of("POST", "PUT", "PATCH").contains(method)) {
                String body = request.body() == null ? "" : request.body();
                if (!hasContentType && !body.isBlank()) {
                    builder.header("Content-Type", "application/json");
                }
                builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<byte[]> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            byte[] bytes = resp.body() == null ? new byte[0] : resp.body();
            int len = Math.min(bytes.length, MAX_RESPONSE_BYTES);
            String bodyText = new String(bytes, 0, len, StandardCharsets.UTF_8);
            return new Response(resp.statusCode(), bodyText, null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Response(0, "", "Requisição interrompida.");
        } catch (IOException ex) {
            return new Response(0, "", "Falha de conexão com o webhook: " + ex.getClass().getSimpleName());
        } catch (IllegalArgumentException ex) {
            return new Response(0, "", "Cabeçalho ou parâmetro HTTP inválido.");
        }
    }

    static boolean isSafePublicHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".local") || lower.endsWith(".internal")) {
            return false;
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) return false;
            for (InetAddress addr : addresses) {
                if (isPrivateOrSpecial(addr)) return false;
            }
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    static boolean isPrivateOrSpecial(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 100.64.0.0/10 (CGNAT) and 169.254.0.0/16 (Link-local / Cloud Metadata)
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 0) return true;
        } else if (bytes.length == 16) {
            // fc00::/7 (Unique Local IPv6)
            int b0 = bytes[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }
}
