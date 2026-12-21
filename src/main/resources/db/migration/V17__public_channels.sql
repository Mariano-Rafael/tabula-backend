CREATE TABLE public_channels (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    portfolio_id VARCHAR(36) NOT NULL,
    project_id VARCHAR(36) NOT NULL,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    name VARCHAR(120) NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE,
    token_prefix VARCHAR(20) NOT NULL,
    allowed_origins VARCHAR(1000) NOT NULL DEFAULT '*',
    widget_title VARCHAR(80) NOT NULL DEFAULT 'Assistente Virtual',
    widget_color VARCHAR(20) NOT NULL DEFAULT '#7c4dff',
    canvas_snapshot MEDIUMTEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_by VARCHAR(36) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMP NULL,
    CONSTRAINT fk_pub_channel_project FOREIGN KEY (project_id) REFERENCES projects(id)
);

CREATE INDEX idx_pub_channel_project ON public_channels(project_id, active, created_at);

CREATE TABLE public_channel_sessions (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    channel_id VARCHAR(36) NOT NULL,
    project_id VARCHAR(36) NOT NULL,
    state_json MEDIUMTEXT NOT NULL,
    closed BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT fk_pub_session_channel FOREIGN KEY (channel_id) REFERENCES public_channels(id)
);

CREATE INDEX idx_pub_session_channel ON public_channel_sessions(channel_id, created_at);
