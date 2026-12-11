package com.tabula.tabula_backend.conversation.controller;

import com.tabula.tabula_backend.conversation.dto.LocalTestDtos.*;
import com.tabula.tabula_backend.conversation.service.LocalTestConversationService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos.PageView;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class LocalTestConversationController {
    private final LocalTestConversationService service;
    public LocalTestConversationController(LocalTestConversationService service) { this.service = service; }

    @PostMapping("/projects/{id}/local-test-conversations")
    public View create(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id, @Valid @RequestBody Create body) {
        return service.create(actor, id.toString(), body);
    }

    @GetMapping("/projects/{id}/local-test-conversations")
    public PageView<View> list(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                               @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return service.list(actor, id.toString(), page, size);
    }

    @GetMapping("/projects/{id}/local-test-conversations/stats")
    public Stats stats(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) { return service.stats(actor, id.toString()); }

    @GetMapping("/local-test-conversations/{id}")
    public View read(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) { return service.read(actor, id.toString()); }

    @GetMapping("/local-test-conversations/{id}/messages")
    public List<Message> messages(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) { return service.messages(actor, id.toString()); }

    @PostMapping("/local-test-conversations/{id}/messages")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void put(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id, @Valid @RequestBody Message message) {
        service.put(actor, id.toString(), message);
    }

    @PostMapping("/local-test-conversations/{id}/close")
    public View close(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) { return service.close(actor, id.toString()); }
}
