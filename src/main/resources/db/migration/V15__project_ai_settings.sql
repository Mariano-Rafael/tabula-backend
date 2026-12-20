CREATE TABLE project_ai_settings (
    project_id VARCHAR(36) NOT NULL PRIMARY KEY,
    system_prompt TEXT NOT NULL,
    nlu_min_confidence DOUBLE NOT NULL DEFAULT 0.80,
    default_temperature DOUBLE NOT NULL DEFAULT 0.40,
    default_max_tokens INT NOT NULL DEFAULT 1024,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT fk_ai_settings_project FOREIGN KEY (project_id) REFERENCES projects(id)
);
