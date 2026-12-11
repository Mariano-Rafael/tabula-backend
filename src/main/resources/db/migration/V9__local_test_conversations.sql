CREATE TABLE local_test_conversations (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    project_id VARCHAR(36) NOT NULL,
    flow_id VARCHAR(36) NOT NULL,
    version_id VARCHAR(36),
    version_revision BIGINT,
    canvas_dirty BOOLEAN NOT NULL,
    created_by VARCHAR(36) NOT NULL,
    state VARCHAR(16) NOT NULL,
    opened_at VARCHAR(35) NOT NULL,
    closed_at VARCHAR(35),
    CONSTRAINT fk_local_conversation_project FOREIGN KEY (project_id) REFERENCES projects(id),
    CONSTRAINT fk_local_conversation_flow FOREIGN KEY (flow_id) REFERENCES flows(id),
    CONSTRAINT fk_local_conversation_creator FOREIGN KEY (created_by) REFERENCES app_users(id)
);
CREATE INDEX idx_local_conversation_project ON local_test_conversations(project_id, opened_at, id);
