CREATE TABLE IF NOT EXISTS spaces (
    id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    type VARCHAR(16) NOT NULL,
    webhook_key VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (webhook_key)
);

CREATE TABLE IF NOT EXISTS app_settings (
    id INT NOT NULL PRIMARY KEY,
    payload LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS review_records (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    space_id INT NOT NULL DEFAULT 1,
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
    space_id INT NOT NULL DEFAULT 1,
    session_key VARCHAR(255) NOT NULL,
    platform VARCHAR(16) NOT NULL,
    gitlab_origin VARCHAR(255) NULL,
    repository VARCHAR(255) NOT NULL,
    pr_number INT NOT NULL,
    payload_json LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (space_id, session_key)
);

CREATE TABLE IF NOT EXISTS review_rules (
    space_id INT NOT NULL DEFAULT 1,
    category VARCHAR(32) NOT NULL,
    rule_key VARCHAR(128) NOT NULL,
    content LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (space_id, category, rule_key)
);

CREATE TABLE IF NOT EXISTS job_queue_state (
    id INT NOT NULL PRIMARY KEY,
    payload_json LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS notification_outbox (
    record_id VARCHAR(64) NOT NULL PRIMARY KEY,
    space_id INT NOT NULL DEFAULT 1,
    started_at VARCHAR(64) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS agent_states (
    space_id INT NOT NULL DEFAULT 1,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    state_key VARCHAR(128) NOT NULL,
    payload LONGTEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (space_id, user_id, session_id, state_key)
);

CREATE TABLE IF NOT EXISTS pr_states (
    space_id INT NOT NULL DEFAULT 1,
    pr_key VARCHAR(255) NOT NULL,
    pr_state VARCHAR(16) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (space_id, pr_key)
);


CREATE TABLE IF NOT EXISTS accounts (
    id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    space_id INT NOT NULL,
    username VARCHAR(64) NOT NULL,
    username_key VARCHAR(64) NOT NULL,
    phone_cipher VARCHAR(255) NOT NULL,
    phone_hash CHAR(64) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    must_change_password TINYINT(1) NOT NULL DEFAULT 0,
    credential_version INT NOT NULL DEFAULT 1,
    created_at_ms BIGINT NOT NULL,
    UNIQUE (username_key),
    UNIQUE (phone_hash),
    INDEX idx_accounts_space (space_id)
);

CREATE TABLE IF NOT EXISTS team_invites (
    id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    space_id INT NOT NULL,
    code_hash CHAR(64) NOT NULL,
    code_cipher VARCHAR(255),
    created_by VARCHAR(64) NOT NULL,
    created_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    used_count INT NOT NULL DEFAULT 0,
    used_by VARCHAR(64),
    used_at_ms BIGINT,
    UNIQUE (code_hash),
    INDEX idx_team_invites_space (space_id)
);

CREATE TABLE IF NOT EXISTS repository_changes (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    space_id INT NOT NULL,
    repository VARCHAR(255) NOT NULL,
    enabled TINYINT(1) NOT NULL,
    username VARCHAR(64) NOT NULL,
    changed_at_ms BIGINT NOT NULL,
    INDEX idx_repository_changes_space (space_id, repository, id)
);
