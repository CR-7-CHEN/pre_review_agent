CREATE TABLE IF NOT EXISTS app_settings (
    id INT NOT NULL PRIMARY KEY,
    payload LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS review_records (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    platform VARCHAR(16) NOT NULL,
    gitlab_origin VARCHAR(255) NULL,
    repository VARCHAR(255) NOT NULL,
    pr_number INT NOT NULL,
    head_sha VARCHAR(64) NOT NULL,
    source_branch VARCHAR(255) NULL,
    target_branch VARCHAR(255) NULL,
    status VARCHAR(32) NOT NULL,
    started_at VARCHAR(64) NOT NULL,
    started_at_ms BIGINT NOT NULL,
    duration_ms BIGINT NOT NULL,
    model_calls INT NOT NULL,
    finding_count INT NOT NULL,
    verification_count INT NOT NULL DEFAULT 0,
    failure_text TEXT NOT NULL,
    findings_json LONGTEXT NOT NULL,
    discarded_json LONGTEXT NOT NULL,
    rule_stats_json LONGTEXT NOT NULL,
    subagents_json LONGTEXT NOT NULL,
    INDEX idx_review_records_started (started_at_ms, id),
    INDEX idx_review_records_status_started (status, started_at_ms),
    INDEX idx_review_records_repo_started (repository, started_at_ms)
);

CREATE TABLE IF NOT EXISTS review_verifications (
    review_id VARCHAR(64) NOT NULL,
    item_index INT NOT NULL,
    agent VARCHAR(64) NULL,
    rule_id VARCHAR(128) NULL,
    severity VARCHAR(16) NULL,
    file_path VARCHAR(512) NULL,
    line_no INT NULL,
    files_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    published TINYINT(1) NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    payload_json LONGTEXT NOT NULL,
    PRIMARY KEY (review_id, item_index),
    INDEX idx_review_verifications_status (status, review_id, item_index),
    INDEX idx_review_verifications_rule (rule_id)
);

CREATE TABLE IF NOT EXISTS review_rule_stats (
    review_id VARCHAR(64) NOT NULL,
    rule_id VARCHAR(128) NOT NULL,
    triggered_count INT NOT NULL DEFAULT 0,
    discarded_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (review_id, rule_id),
    INDEX idx_review_rule_stats_rule (rule_id)
);

CREATE TABLE IF NOT EXISTS pr_sessions (
    session_key VARCHAR(255) NOT NULL PRIMARY KEY,
    platform VARCHAR(16) NOT NULL,
    gitlab_origin VARCHAR(255) NULL,
    repository VARCHAR(255) NOT NULL,
    pr_number INT NOT NULL,
    payload_json LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS review_rules (
    category VARCHAR(32) NOT NULL,
    rule_key VARCHAR(128) NOT NULL,
    content LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (category, rule_key)
);

CREATE TABLE IF NOT EXISTS job_queue_state (
    id INT NOT NULL PRIMARY KEY,
    payload_json LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS notification_outbox (
    record_id VARCHAR(64) NOT NULL PRIMARY KEY,
    started_at VARCHAR(64) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS agent_states (
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    state_key VARCHAR(128) NOT NULL,
    payload LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, session_id, state_key)
);

CREATE TABLE IF NOT EXISTS pr_states (
    pr_key VARCHAR(255) NOT NULL PRIMARY KEY,
    pr_state VARCHAR(16) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);
