package com.tabula.tabula_backend.runtime.webhook;

import com.tabula.tabula_backend.runtime.observability.TabulaMetrics;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import org.springframework.beans.factory.annotation.Autowired;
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
    private TabulaMetrics metrics;

    @Autowired(required = false)
    public void setMetrics(TabulaMetrics metrics) {
        this.metrics = metrics;
    }

    public WebhookHttpClient() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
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
        if (uri.getUserInfo() != null) {
            return new Response(0, "", "URL com credenciais embutidas não é permitida.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return new Response(0, "", "Host inválido na URL.");
        }
        long startedAt = System.nanoTime();
        if (!isSafePublicHost(host)) {
            log.warn("Blocked SSRF webhook attempt to host={}", host);
            if (metrics != null) metrics.recordWebhookCall(method, "blocked", System.nanoTime() - startedAt);
            return new Response(0, "", "Destino bloqueado por política de segurança (rede interna/privada).");
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(6))
                    .header("User-Agent", "Tabula-Webhook/1.0")
                    .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.8");

            boolean hasContentType = false;
            if (request.headers() != null) {
                for (Map.Entry<String, String> entry : request.headers().entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    String key = sanitizeHeader(entry.getKey()).strip();
                    if (key.isEmpty() || BLOCKED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) continue;
                    if ("content-type".equalsIgnoreCase(key)) hasContentType = true;
                    builder.header(key, sanitizeHeader(entry.getValue()));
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

            HttpResponse<InputStream> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            String bodyText = readBounded(resp.body(), MAX_RESPONSE_BYTES);
            if (metrics != null) {
                String status = resp.statusCode() >= 200 && resp.statusCode() < 400 ? "ok" : "http_error";
                metrics.recordWebhookCall(method, status, System.nanoTime() - startedAt);
            }
            return new Response(resp.statusCode(), bodyText, null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (metrics != null) metrics.recordWebhookCall(method, "error", System.nanoTime() - startedAt);
            return new Response(0, "", "Requisição interrompida.");
        } catch (IOException ex) {
            if (metrics != null) metrics.recordWebhookCall(method, "error", System.nanoTime() - startedAt);
            return new Response(0, "", "Falha de conexão com o webhook: " + ex.getClass().getSimpleName());
        } catch (IllegalArgumentException ex) {
            if (metrics != null) metrics.recordWebhookCall(method, "error", System.nanoTime() - startedAt);
            return new Response(0, "", "Cabeçalho ou parâmetro HTTP inválido.");
        }
    }

    private static String readBounded(InputStream stream, int maxBytes) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream) {
            var out = new ByteArrayOutputStream(Math.min(4096, maxBytes));
            byte[] buffer = new byte[8192];
            int remaining = maxBytes;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read == -1) break;
                out.write(buffer, 0, read);
                remaining -= read;
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String sanitizeHeader(String value) {
        return value.replace("\r", "").replace("\n", "").replace("\0", "");
    }

    static boolean isSafePublicHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".local") || lower.endsWith(".internal")
                || !lower.contains(".")) {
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
            return isPrivateOrSpecialV4(bytes[0] & 0xFF, bytes[1] & 0xFF);
        } else if (bytes.length == 16) {
            // fc00::/7 (Unique Local IPv6)
            int b0 = bytes[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;
            // ::ffff:0:0/96 (IPv4-mapped IPv6)
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) { v4Mapped = false; break; }
            }
            if (v4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                return isPrivateOrSpecialV4(bytes[12] & 0xFF, bytes[13] & 0xFF);
            }
        }
        return false;
    }

    private static boolean isPrivateOrSpecialV4(int b0, int b1) {
        // 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8, 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (Link-local/Metadata),
        // 172.16.0.0/12, 192.168.0.0/16, 198.18.0.0/15 (Benchmark), 240.0.0.0/4 (Reserved)
        if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 240) return true;
        if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
        if (b0 == 169 && b1 == 254) return true;
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
        if (b0 == 192 && b1 == 168) return true;
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
        return false;
    }
}
