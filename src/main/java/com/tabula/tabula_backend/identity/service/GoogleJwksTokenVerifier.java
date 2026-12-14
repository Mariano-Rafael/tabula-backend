package com.tabula.tabula_backend.identity.service;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class GoogleJwksTokenVerifier implements GoogleTokenVerifier {
    private static final URI GOOGLE_JWKS_URI = URI.create("https://www.googleapis.com/oauth2/v3/certs");
    private static final Set<String> VALID_ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");
    private static final Duration CACHE_TTL = Duration.ofHours(6);

    private final ObjectMapper mapper;
    private final HttpClient http;
    private final Map<String, PublicKey> cachedKeys = new ConcurrentHashMap<>();
    private volatile Instant cacheLoadedAt = Instant.EPOCH;

    public GoogleJwksTokenVerifier(ObjectMapper mapper) {
        this.mapper = mapper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public GoogleClaims verify(String idToken, String expectedClientId) {
        if (expectedClientId == null || expectedClientId.isBlank()) {
            throw new IdentityException(HttpStatus.SERVICE_UNAVAILABLE, "GOOGLE_AUTH_DISABLED",
                    "Login com Google não está configurado neste servidor.");
        }
        if (idToken == null || idToken.isBlank()) {
            throw invalidToken();
        }
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) {
            throw invalidToken();
        }
        try {
            JsonNode header = mapper.readTree(decodeBase64Url(parts[0]));
            JsonNode payload = mapper.readTree(decodeBase64Url(parts[1]));
            String alg = header.path("alg").asString("");
            String kid = header.path("kid").asString("");
            if (!"RS256".equals(alg) || kid.isBlank()) {
                throw invalidToken();
            }

            PublicKey key = resolveKey(kid);
            if (key == null) {
                throw invalidToken();
            }

            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(key);
            sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!sig.verify(decodeBase64Url(parts[2]))) {
                throw invalidToken();
            }

            String issuer = payload.path("iss").asString("");
            String audience = payload.path("aud").asString("");
            long exp = payload.path("exp").asLong(0L);
            String sub = payload.path("sub").asString("");
            String email = payload.path("email").asString("");
            boolean emailVerified = payload.path("email_verified").asBoolean(false);
            String name = payload.path("name").asString("");

            if (!VALID_ISSUERS.contains(issuer) || !expectedClientId.equals(audience)
                    || exp <= Instant.now().getEpochSecond() || sub.isBlank() || email.isBlank() || !emailVerified) {
                throw invalidToken();
            }

            if (name.isBlank()) {
                name = email.substring(0, email.indexOf('@'));
            }
            return new GoogleClaims(sub, email, true, name);
        } catch (IdentityException ex) {
            throw ex;
        } catch (Exception ex) {
            throw invalidToken();
        }
    }

    private PublicKey resolveKey(String kid) throws Exception {
        if (Instant.now().isAfter(cacheLoadedAt.plus(CACHE_TTL)) || !cachedKeys.containsKey(kid)) {
            refreshKeys();
        }
        return cachedKeys.get(kid);
    }

    private synchronized void refreshKeys() throws Exception {
        if (Instant.now().isBefore(cacheLoadedAt.plusSeconds(30)) && !cachedKeys.isEmpty()) {
            return;
        }
        HttpRequest req = HttpRequest.newBuilder(GOOGLE_JWKS_URI)
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IdentityException(HttpStatus.BAD_GATEWAY, "GOOGLE_KEYS_UNAVAILABLE",
                    "Não foi possível validar o login com o Google no momento.");
        }
        JsonNode root = mapper.readTree(resp.body());
        JsonNode keys = root.path("keys");
        if (!keys.isArray()) {
            return;
        }
        Map<String, PublicKey> next = new ConcurrentHashMap<>();
        KeyFactory factory = KeyFactory.getInstance("RSA");
        for (JsonNode entry : keys) {
            String kid = entry.path("kid").asString("");
            String n = entry.path("n").asString("");
            String e = entry.path("e").asString("");
            if (!kid.isBlank() && !n.isBlank() && !e.isBlank()) {
                BigInteger modulus = new BigInteger(1, decodeBase64Url(n));
                BigInteger exponent = new BigInteger(1, decodeBase64Url(e));
                next.put(kid, factory.generatePublic(new RSAPublicKeySpec(modulus, exponent)));
            }
        }
        if (!next.isEmpty()) {
            cachedKeys.clear();
            cachedKeys.putAll(next);
            cacheLoadedAt = Instant.now();
        }
    }

    private static byte[] decodeBase64Url(String part) {
        return Base64.getUrlDecoder().decode(part);
    }

    private static IdentityException invalidToken() {
        return new IdentityException(HttpStatus.UNAUTHORIZED, "INVALID_GOOGLE_TOKEN",
                "Token do Google inválido ou expirado.");
    }
}
