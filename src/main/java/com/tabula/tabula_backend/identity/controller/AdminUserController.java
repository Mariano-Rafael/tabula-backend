package com.tabula.tabula_backend.identity.controller;

import com.tabula.tabula_backend.identity.dto.AccountDtos.*;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.service.AccountService;
import jakarta.validation.Valid;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUserController {
    private final AccountService accounts;

    public AdminUserController(AccountService accounts) {
        this.accounts = accounts;
    }

    @GetMapping
    public List<View> list(@AuthenticationPrincipal AccountPrincipal actor) {
        return accounts.listByAdmin(actor);
    }

    @PostMapping
    public ResponseEntity<View> create(@AuthenticationPrincipal AccountPrincipal actor, @Valid @RequestBody Create input) {
        View result = accounts.create(actor, input);
        return ResponseEntity.created(URI.create("/api/v1/admin/users/" + result.id())).body(result);
    }

    @PatchMapping("/{id}")
    public View update(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                       @Valid @RequestBody AdminUpdate input) {
        return accounts.updateByAdmin(actor, id.toString(), input);
    }

    @PostMapping("/{id}/reset-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resetPassword(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                              @Valid @RequestBody AdminResetPassword input) {
        accounts.resetPasswordByAdmin(actor, id.toString(), input);
    }

    @PostMapping("/{id}/revoke-sessions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeSessions(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        accounts.revokeSessionsByAdmin(actor, id.toString());
    }

    @GetMapping("/{id}")
    public View find(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        return accounts.findByAdmin(actor, id.toString());
    }
}
