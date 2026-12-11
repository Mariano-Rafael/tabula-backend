package com.tabula.tabula_backend.flow.repository;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import java.util.Optional;

public interface ProjectNluStore {
    Optional<Stored> find(String portfolioId, String projectId);
    boolean save(String portfolioId, String projectId, long expectedRevision, Library library);
}
