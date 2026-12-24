USE routelens;
CREATE TABLE IF NOT EXISTS evaluation_budget (
    budget_id CHAR(36) PRIMARY KEY,
    owner VARBINARY(256) NOT NULL,
    creation_key CHAR(36) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    cells JSON NOT NULL,
    created_us BIGINT NOT NULL,
    deadline_us BIGINT NOT NULL,
    parallelism TINYINT NOT NULL,
    ledger JSON NOT NULL,
    UNIQUE KEY creation(owner,creation_key)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_budget_task (
    task_id CHAR(36) PRIMARY KEY,
    budget_id CHAR(36) NOT NULL,
    group_no TINYINT NOT NULL,
    side CHAR(1) NOT NULL,
    slot_no TINYINT NOT NULL,
    current_flag TINYINT NULL,
    stage VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
    blocked_reason VARCHAR(32),
    reservation JSON,
    settled JSON,
    input_source VARCHAR(16),
    output_source VARCHAR(16),
    UNIQUE KEY position_current(budget_id,group_no,side,slot_no,current_flag),
    FOREIGN KEY (task_id) REFERENCES evaluation_task(task_id),
    FOREIGN KEY (budget_id) REFERENCES evaluation_budget(budget_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_budget_addition (
    budget_id CHAR(36) NOT NULL,
    addition_key CHAR(36) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    receipt JSON NOT NULL,
    PRIMARY KEY (budget_id,addition_key),
    FOREIGN KEY (budget_id) REFERENCES evaluation_budget(budget_id)
) ENGINE=InnoDB;
INSERT IGNORE INTO evaluation_schema VALUES (3);
