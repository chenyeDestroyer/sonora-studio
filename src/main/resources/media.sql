CREATE TABLE IF NOT EXISTS studio_work (
    id CHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(8) NOT NULL,
    prompt TEXT NOT NULL,
    generation_options JSON NULL,
    status VARCHAR(12) NOT NULL,
    cost INT NOT NULL,
    attempt CHAR(36) NULL,
    lease_until DATETIME(6) NULL,
    error_message VARCHAR(200) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_work_request (user_id, request_id),
    KEY ix_work_queue (status, lease_until, created_at),
    KEY ix_work_library (user_id, created_at)
);

SELECT GET_LOCK(CONCAT('sonora-work-',LEFT(SHA2(DATABASE(),256),32)),-1);
SET @sonora_work_ddl = IF(
    EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='studio_work' AND column_name='generation_options'),
    'SELECT 1',
    'ALTER TABLE studio_work ADD COLUMN generation_options JSON NULL'
);
PREPARE sonora_work_migration FROM @sonora_work_ddl;
EXECUTE sonora_work_migration;
DEALLOCATE PREPARE sonora_work_migration;
SELECT RELEASE_LOCK(CONCAT('sonora-work-',LEFT(SHA2(DATABASE(),256),32)));
