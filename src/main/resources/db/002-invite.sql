USE invite_p1_dev;

CREATE TABLE IF NOT EXISTS invite_app (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    owner_id BIGINT UNSIGNED NOT NULL,
    name VARCHAR(100) NOT NULL,
    INDEX(owner_id),
    FOREIGN KEY(owner_id) REFERENCES tb_user(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS issue_batch (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    app_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    total INT NOT NULL,
    reserved INT NOT NULL DEFAULT 0,
    activated INT NOT NULL DEFAULT 0,
    opens_at DATETIME(6) NOT NULL,
    closes_at DATETIME(6) NOT NULL,
    activation_seconds INT NOT NULL,
    status VARCHAR(20) NOT NULL,
    FOREIGN KEY(app_id) REFERENCES invite_app(id),
    CHECK(total>0 AND reserved>=0 AND activated>=0 AND reserved+activated<=total),
    CHECK(closes_at>opens_at AND activation_seconds>0),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS invite_claim (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    app_id BIGINT NOT NULL,
    batch_id BIGINT NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempt INT NOT NULL DEFAULT 1,
    reservation_id VARCHAR(36) NOT NULL UNIQUE,
    reservation_state VARCHAR(20) NOT NULL,
    UNIQUE(batch_id,user_id),
    FOREIGN KEY(batch_id) REFERENCES issue_batch(id),
    FOREIGN KEY(user_id) REFERENCES tb_user(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS app_slot (
    app_id BIGINT NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    claim_id BIGINT NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL,
    PRIMARY KEY(app_id,user_id),
    FOREIGN KEY(claim_id) REFERENCES invite_claim(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS personal_code (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    claim_id BIGINT NOT NULL UNIQUE,
    code_digest VARCHAR(64) NOT NULL UNIQUE,
    code_ciphertext TEXT NOT NULL,
    status VARCHAR(20) NOT NULL,
    issued_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    activated_at DATETIME(6),
    INDEX(status,expires_at),
    FOREIGN KEY(claim_id) REFERENCES invite_claim(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS user_app_qualification (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    app_id BIGINT NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    claim_id BIGINT NOT NULL UNIQUE,
    activated_at DATETIME(6) NOT NULL,
    UNIQUE(app_id,user_id),
    FOREIGN KEY(claim_id) REFERENCES invite_claim(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS invite_outbox (
    id VARCHAR(36) PRIMARY KEY,
    aggregate_id BIGINT NOT NULL,
    event_type VARCHAR(40) NOT NULL,
    attempt INT NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(20) NOT NULL,
    next_retry_at DATETIME(6),
    lease_until DATETIME(6),
    retry_count INT NOT NULL DEFAULT 0,
    UNIQUE(aggregate_id,event_type,attempt),
    INDEX(status,next_retry_at),
    FOREIGN KEY(aggregate_id) REFERENCES invite_claim(id),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;
