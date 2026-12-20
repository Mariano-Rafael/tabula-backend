package com.tabula.tabula_backend.flow.controller;

import com.tabula.tabula_backend.flow.dto.ProjectKnowledgeDtos.*;
import com.tabula.tabula_backend.flow.service.ProjectKnowledgeService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/knowledge")
public class ProjectKnowledgeController {
    private final ProjectKnowledgeService knowledge;

    public ProjectKnowledgeController(ProjectKnowledgeService knowledge) {
        this.knowledge = knowledge;
    }

    @GetMapping
    public ResponseEntity<List<DocumentView>> listDocs(@AuthenticationPrincipal AccountPrincipal actor,
                                                       @PathVariable UUID projectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(knowledge.list(actor, projectId.toString()));
    }

    @PostMapping
    public ResponseEntity<DocumentView> createDoc(@AuthenticationPrincipal AccountPrincipal actor,
                                                  @PathVariable UUID projectId,
                                                  @Valid @RequestBody DocumentRequest payload) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(knowledge.create(actor, projectId.toString(), payload));
    }

    @PutMapping("/{docId}")
    public ResponseEntity<DocumentView> updateDoc(@AuthenticationPrincipal AccountPrincipal actor,
                                                  @PathVariable UUID projectId,
                                                  @PathVariable UUID docId,
                                                  @Valid @RequestBody DocumentRequest payload) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(knowledge.update(actor, projectId.toString(), docId.toString(), payload));
    }

    @DeleteMapping("/{docId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeDoc(@AuthenticationPrincipal AccountPrincipal actor,
                          @PathVariable UUID projectId,
                          @PathVariable UUID docId) {
        knowledge.delete(actor, projectId.toString(), docId.toString());
    }

    @PostMapping("/search")
    public ResponseEntity<SearchResponse> searchDocs(@AuthenticationPrincipal AccountPrincipal actor,
                                                     @PathVariable UUID projectId,
                                                     @Valid @RequestBody SearchRequest payload) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new SearchResponse(knowledge.search(actor, projectId.toString(), payload.query(), 3)));
    }
}
