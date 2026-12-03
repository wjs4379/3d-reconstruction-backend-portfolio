-- Do not infer an old FAILED model's origin from its room_data or revive it automatically.
-- The new nullable fields only identify failures recorded by this application version.
ALTER TABLE room_3d_models
    ADD COLUMN failure_origin VARCHAR(20) NULL,
    ADD COLUMN failure_phase VARCHAR(20) NULL,
    ADD CONSTRAINT ck_model_failure_origin CHECK (failure_origin IS NULL OR failure_origin IN ('DISPATCH', 'AI')),
    ADD CONSTRAINT ck_model_failure_phase CHECK (failure_phase IS NULL OR failure_phase IN ('ANALYZE', 'RECONSTRUCT')),
    ADD INDEX idx_model_recovery_discovery (status, uploaded_at, model_id);

CREATE TABLE ai_result_recovery (
    id BIGINT NOT NULL AUTO_INCREMENT,
    model_id BIGINT NOT NULL,
    phase VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    check_count INT NOT NULL,
    consecutive_failures INT NOT NULL,
    next_check_at DATETIME(6) NOT NULL,
    deadline_at DATETIME(6) NOT NULL,
    lock_token VARCHAR(64) NULL,
    locked_until DATETIME(6) NULL,
    last_error_code VARCHAR(100) NULL,
    last_error VARCHAR(500) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_ai_recovery_model FOREIGN KEY (model_id) REFERENCES room_3d_models (model_id),
    CONSTRAINT uk_ai_recovery_model_phase UNIQUE (model_id, phase),
    CONSTRAINT ck_ai_recovery_phase CHECK (phase IN ('ANALYZE', 'RECONSTRUCT')),
    CONSTRAINT ck_ai_recovery_status CHECK (status IN ('WAITING', 'CHECKING', 'RESOLVED', 'EXHAUSTED')),
    CONSTRAINT ck_ai_recovery_counts CHECK (check_count >= 0 AND consecutive_failures >= 0),
    INDEX idx_ai_recovery_ready (status, next_check_at, id),
    INDEX idx_ai_recovery_lease (status, locked_until, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
