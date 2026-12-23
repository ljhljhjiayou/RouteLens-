USE routelens;
CREATE TABLE IF NOT EXISTS evaluation_measurement (
    task_id CHAR(36) PRIMARY KEY,
    summary JSON NOT NULL,
    FOREIGN KEY (task_id) REFERENCES evaluation_task(task_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS evaluation_progress (
    task_id CHAR(36) NOT NULL,
    seq TINYINT NOT NULL CHECK (seq BETWEEN 1 AND 5),
    kind VARCHAR(16) NOT NULL,
    elapsed_ns BIGINT,
    PRIMARY KEY (task_id,seq),
    UNIQUE (task_id,kind),
    FOREIGN KEY (task_id) REFERENCES evaluation_task(task_id)
) ENGINE=InnoDB;
SELECT task_id,summary FROM evaluation_measurement LIMIT 0;
SELECT task_id,seq,kind,elapsed_ns FROM evaluation_progress LIMIT 0;
INSERT IGNORE INTO evaluation_schema VALUES (2);
