package com.tabula.tabula_backend.flow.controller;

import com.tabula.tabula_backend.flow.dto.ProjectAiSettingsDtos.Settings;
import com.tabula.tabula_backend.flow.service.ProjectAiSettingsService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{id}/ai-settings")
public class ProjectAiSettingsController {
    private final ProjectAiSettingsService service;

    public ProjectAiSettingsController(ProjectAiSettingsService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Settings> read(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.read(actor, id.toString()));
    }

    @PutMapping
    public ResponseEntity<Settings> save(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                                         @Valid @RequestBody Settings settings) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.save(actor, id.toString(), settings));
    }
}
