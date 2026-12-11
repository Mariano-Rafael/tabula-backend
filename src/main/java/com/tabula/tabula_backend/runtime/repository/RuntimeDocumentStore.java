package com.tabula.tabula_backend.runtime.repository;

import java.util.Optional;

/** Immutable documents. SQL is the sole authority for publication. */
public interface RuntimeDocumentStore {
    void insert(String id, String portfolioId, String sessionId, String content);
    Optional<String> find(String id, String portfolioId, String sessionId);
}
