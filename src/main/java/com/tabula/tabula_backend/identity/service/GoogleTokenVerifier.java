package com.tabula.tabula_backend.identity.service;

public interface GoogleTokenVerifier {
    record GoogleClaims(String sub, String email, boolean emailVerified, String name) {
    }

    GoogleClaims verify(String idToken, String expectedClientId);
}
