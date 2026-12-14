ALTER TABLE app_users ADD COLUMN google_sub VARCHAR(255) NULL;
ALTER TABLE app_users ADD COLUMN auth_provider VARCHAR(32) NOT NULL DEFAULT 'LOCAL';
ALTER TABLE app_users ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE app_users ADD COLUMN created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
ALTER TABLE app_users ADD COLUMN last_login_at TIMESTAMP(6) NULL;

CREATE UNIQUE INDEX uq_app_users_google_sub ON app_users (google_sub);

CREATE TABLE auth_verification_codes (
    id VARCHAR(36) PRIMARY KEY,
    email VARCHAR(254) NOT NULL,
    purpose VARCHAR(32) NOT NULL,
    code_hash VARCHAR(100) NOT NULL,
    pending_name VARCHAR(120) NULL,
    pending_password_hash VARCHAR(100) NULL,
    attempts INT NOT NULL DEFAULT 0,
    expires_at TIMESTAMP(6) NOT NULL,
    consumed_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE INDEX idx_auth_verification_email_purpose
    ON auth_verification_codes (email, purpose, created_at);
