package com.tabula.tabula_backend.identity.dto;

import com.tabula.tabula_backend.identity.model.AccountUser;
import jakarta.validation.constraints.*;

import java.time.Instant;

public final class AccountDtos {
    private AccountDtos() {
    }

    public record Login(@NotBlank @Email @Size(max = 254) String email,
                        @NotBlank @Size(max = 72) String password) {
    }

    public record GoogleLogin(@NotBlank @Size(max = 8192) String credential) {
    }

    public record RegisterRequest(@NotBlank @Size(max = 120) String name,
                                  @NotBlank @Email @Size(max = 254) String email,
                                  @NotBlank @Size(min = 8, max = 72) String password) {
    }

    public record RegisterVerify(@NotBlank @Email @Size(max = 254) String email,
                                 @NotBlank @Pattern(regexp = "\\d{6}", message = "Informe o código de 6 dígitos.") String code) {
    }

    public record PasswordResetRequest(@NotBlank @Email @Size(max = 254) String email) {
    }

    public record PasswordResetConfirm(@NotBlank @Email @Size(max = 254) String email,
                                       @NotBlank @Pattern(regexp = "\\d{6}", message = "Informe o código de 6 dígitos.") String code,
                                       @NotBlank @Size(min = 8, max = 72) String newPassword) {
    }

    public record AuthConfigView(boolean googleEnabled, String googleClientId, boolean allowSelfRegistration) {
    }

    public record Create(@NotBlank @Size(max = 120) String name,
                         @NotBlank @Email @Size(max = 254) String email,
                         @NotBlank @Size(min = 8, max = 72) String password,
                         boolean admin) {
    }

    public record Profile(@Size(min = 1, max = 120) String name,
                          @Email @Size(min = 3, max = 254) String email) {
    }

    public record Password(@NotBlank @Size(max = 72) String currentPassword,
                           @NotBlank @Size(min = 8, max = 72) String newPassword) {
    }

    public record AdminUpdate(@Size(min = 1, max = 120) String name,
                              @Email @Size(min = 3, max = 254) String email,
                              Boolean admin, Boolean active) {
    }

    public record AdminResetPassword(@NotBlank @Size(min = 8, max = 72) String newPassword) {
    }

    public record View(String id, String name, String email, boolean admin, boolean active,
                       String authProvider, boolean emailVerified, Instant createdAt, Instant lastLoginAt) {
        public static View from(AccountUser user) {
            return new View(
                    user.getId(),
                    user.getName(),
                    user.getEmail(),
                    user.isAdmin(),
                    user.isActive(),
                    user.getAuthProvider(),
                    user.isEmailVerified(),
                    user.getCreatedAt(),
                    user.getLastLoginAt());
        }
    }
}
