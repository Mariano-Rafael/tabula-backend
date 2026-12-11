ALTER TABLE runtime_sessions ADD COLUMN closed_revision BIGINT NULL;

CREATE INDEX idx_runtime_sessions_owner_listing ON runtime_sessions(project_id, created_by, id);
