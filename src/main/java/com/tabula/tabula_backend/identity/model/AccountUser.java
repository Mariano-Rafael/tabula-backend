package com.tabula.tabula_backend.identity.model;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "app_users")
public class AccountUser {
    @Id
    @Column(length = 36)
    private String id;
    @Column(nullable = false, length = 120)
    private String name;
    @Column(nullable = false, unique = true, length = 254)
    private String email;
    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;
    @Column(name = "google_sub", unique = true, length = 255)
    private String googleSub;
    @Column(name = "auth_provider", nullable = false, length = 32)
    private String authProvider;
    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "last_login_at")
    private Instant lastLoginAt;
    @Column(nullable = false)
    private boolean admin;
    @Column(nullable = false)
    private boolean active;
    @Column(name = "auth_version", nullable = false)
    private long authVersion;
    @Version
    @Column(name = "row_version", nullable = false)
    private long rowVersion;

    protected AccountUser() {
    }

    public AccountUser(String name, String email, String passwordHash, boolean admin) {
        this.id = UUID.randomUUID().toString();
        this.name = name;
        this.email = email;
        this.passwordHash = passwordHash;
        this.authProvider = "LOCAL";
        this.emailVerified = true;
        this.createdAt = Instant.now();
        this.admin = admin;
        this.active = true;
    }

    public static AccountUser fromGoogle(String name, String email, String googleSub, String randomPasswordHash) {
        AccountUser user = new AccountUser(name, email, randomPasswordHash, false);
        user.googleSub = googleSub;
        user.authProvider = "GOOGLE";
        user.emailVerified = true;
        return user;
    }

    public void linkGoogle(String googleSub) {
        this.googleSub = googleSub;
        this.emailVerified = true;
        if ("LOCAL".equals(this.authProvider)) {
            this.authProvider = "BOTH";
        }
    }

    public void markLogin(Instant when) {
        this.lastLoginAt = when;
    }

    public void updateProfile(String name, String email) {
        this.name = name;
        if (!this.email.equals(email)) {
            this.authVersion++;
        }
        this.email = email;
    }

    public void updateAccess(boolean admin, boolean active) {
        if (this.admin != admin || this.active != active) {
            this.authVersion++;
        }
        this.admin = admin;
        this.active = active;
    }

    public void changePassword(String passwordHash) {
        this.passwordHash = passwordHash;
        if ("GOOGLE".equals(this.authProvider)) {
            this.authProvider = "BOTH";
        }
        this.authVersion++;
    }

    public void revokeSessions() {
        this.authVersion++;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getGoogleSub() {
        return googleSub;
    }

    public String getAuthProvider() {
        return authProvider;
    }

    public boolean isEmailVerified() {
        return emailVerified;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }

    public boolean isAdmin() {
        return admin;
    }

    public boolean isActive() {
        return active;
    }

    public long getAuthVersion() {
        return authVersion;
    }
}
