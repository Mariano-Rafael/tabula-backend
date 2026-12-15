package com.tabula.tabula_backend.conversation.repository;

import com.tabula.tabula_backend.conversation.model.Conversation;

import java.util.Optional;

import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;

public interface ConversationRepository extends JpaRepository<Conversation, String> {
    Optional<Conversation> findByProjectIdAndOpenKey(String projectId, String openKey);

    Page<Conversation> findByProjectId(String projectId, Pageable pageable);

    @Query("select c.projectId from Conversation c where c.id = :id")
    Optional<String> findProjectId(String id);

    @Query(value = "SELECT * FROM conversations WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<Conversation> findLocked(String id);
}
