package com.tabula.tabula_backend.flow.controller;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.service.ProjectNluService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects/{id}/nlu-library")
public class ProjectNluController {
    private final ProjectNluService service;
    public ProjectNluController(ProjectNluService service) { this.service = service; }
    @GetMapping
    public ResponseEntity<Library> read(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        return result(service.read(actor, id.toString()));
    }
    @PutMapping
    public ResponseEntity<Library> save(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                                        @RequestHeader(value = "If-Match", required = false) String etag, @Valid @RequestBody Library library) {
        return result(service.save(actor, id.toString(), etag, library));
    }
    private static ResponseEntity<Library> result(Stored stored) {
        return ResponseEntity.ok().eTag("\"nlu-" + stored.revision() + "\"").cacheControl(CacheControl.noStore()).body(stored.library());
    }
}
