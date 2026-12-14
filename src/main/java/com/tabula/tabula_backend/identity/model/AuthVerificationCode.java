package com.tabula.tabula_backend.identity.model;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "auth_verification_codes")
public class AuthVerificationCode {
    public static final String PURPOSE_REGISTER = "REGISTER";
    public static final String PURPOSE_RESET_PASSWORD = "RESET_PASSWORD";

    @Id
    @Column(length = 36)
    private String id;
    @Column(nullable = false, length = 254)
    private String email;
    @Column(nullable = false, length = 32)
    private String purpose;
    @Column(name = "code_hash", nullable = false, length = 100)
    private String codeHash;
    @Column(name = "pending_name", length = 120)
    private String pendingName;
    @Column(name = "pending_password_hash", length = 100)
    private String pendingPasswordHash;
    @Column(nullable = false)
    private int attempts;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "consumed_at")
    private Instant consumedAt;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected AuthVerificationCode() {
    }

    public AuthVerificationCode(String email, String purpose, String codeHash, String pendingName,
                                String pendingPasswordHash, Instant expiresAt, Instant createdAt) {
        this.id = UUID.randomUUID().toString();
        this.email = email;
        this.purpose = purpose;
        this.codeHash = codeHash;
        this.pendingName = pendingName;
        this.pendingPasswordHash = pendingPasswordHash;
        this.attempts = 0;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
    }

    public void incrementAttempts() {
        this.attempts++;
    }

    public void consume(Instant when) {
        this.consumedAt = when;
    }

    public boolean isConsumed() {
        return consumedAt != null;
    }

    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    public String getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPurpose() {
        return purpose;
    }

    public String getCodeHash() {
        return codeHash;
    }

    public String getPendingName() {
        return pendingName;
    }

    public String getPendingPasswordHash() {
        return pendingPasswordHash;
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getConsumedAt() {
        return consumedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
