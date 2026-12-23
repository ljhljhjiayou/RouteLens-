USE routelens;
CREATE TABLE IF NOT EXISTS evaluation_task (
    task_id CHAR(36) PRIMARY KEY,
    owner_kind VARCHAR(8) NOT NULL,
    owner_id VARBINARY(256) NOT NULL,
    idempotency_key CHAR(36) NOT NULL,
    plan_digest CHAR(64) NOT NULL,
    plan_version INT NOT NULL,
    request_limit TINYINT NOT NULL CHECK (request_limit IN (0,1)),
    state VARCHAR(32) NOT NULL,
    created_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY submission (owner_kind, owner_id, idempotency_key),
    KEY pending (state, updated_at)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_outbox (
    task_id CHAR(36) NOT NULL,
    event_version INT NOT NULL,
    state VARCHAR(16) NOT NULL,
    lease_token CHAR(36),
    due_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
    sends INT NOT NULL DEFAULT 0,
    last_error VARCHAR(32),
    PRIMARY KEY (task_id, event_version),
    FOREIGN KEY (task_id) REFERENCES evaluation_task(task_id),
    KEY dispatch (state, due_at)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_attempt (
    task_id CHAR(36) PRIMARY KEY,
    execution_token CHAR(36) NOT NULL,
    phase VARCHAR(32) NOT NULL,
    quota VARCHAR(16) NOT NULL,
    intent_at TIMESTAMP(6) NULL,
    finished_at TIMESTAMP(6) NULL,
    outcome VARCHAR(16),
    reason VARCHAR(32),
    http_status INT,
    prompt_tokens BIGINT,
    completion_tokens BIGINT,
    total_tokens BIGINT,
    FOREIGN KEY (task_id) REFERENCES evaluation_task(task_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_schema (version INT PRIMARY KEY) ENGINE=InnoDB;
INSERT IGNORE INTO evaluation_schema VALUES (1);
