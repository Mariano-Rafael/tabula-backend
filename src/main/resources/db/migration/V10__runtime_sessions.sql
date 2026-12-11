CREATE TABLE runtime_sessions (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    project_id VARCHAR(36) NOT NULL,
    portfolio_id VARCHAR(36) NOT NULL,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36) NOT NULL,
    version_revision BIGINT NOT NULL,
    version_checksum VARCHAR(64) NOT NULL,
    created_by VARCHAR(36) NOT NULL,
    open_key_hash VARCHAR(64) NOT NULL,
    open_request_hash VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(36) NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    CONSTRAINT uk_runtime_open UNIQUE(project_id, created_by, open_key_hash)
);

CREATE TABLE runtime_session_events (
    session_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    document_id VARCHAR(36) NOT NULL,
    document_hash VARCHAR(64) NOT NULL,
    PRIMARY KEY (session_id, revision),
    CONSTRAINT uk_runtime_event_key UNIQUE(session_id, key_hash),
    CONSTRAINT fk_runtime_event_session FOREIGN KEY (session_id) REFERENCES runtime_sessions(id)
);
