CREATE TABLE IF NOT EXISTS studio_order_request (
  request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  activity_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  phase VARCHAR(16) NOT NULL,
  reason VARCHAR(32),
  send_attempts INT NOT NULL DEFAULT 0,
  retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  INDEX ix_request_retry (phase,retry_at),
  INDEX ix_request_user (user_id,created_at,request_id),
  INDEX ix_request_activity (activity_id,phase)
) ENGINE=InnoDB;

SELECT GET_LOCK(CONCAT('sonora-orders-',LEFT(SHA2(DATABASE(),256),32)),-1);
SET @sonora_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='studio_order_request' AND column_name='send_attempts'),
  'SELECT 1',
  'ALTER TABLE studio_order_request ADD COLUMN send_attempts INT NOT NULL DEFAULT 0'
);
PREPARE sonora_migration FROM @sonora_ddl;
EXECUTE sonora_migration;
DEALLOCATE PREPARE sonora_migration;

SET @sonora_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='studio_order_request' AND index_name='ix_request_user'),
  'SELECT 1',
  'CREATE INDEX ix_request_user ON studio_order_request(user_id,created_at,request_id)'
);
PREPARE sonora_migration FROM @sonora_ddl;
EXECUTE sonora_migration;
DEALLOCATE PREPARE sonora_migration;

CREATE TABLE IF NOT EXISTS studio_order (
  request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  activity_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  status VARCHAR(20) NOT NULL,
  credits INT NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  paid_at DATETIME(3),
  closed_at DATETIME(3),
  refund_until DATETIME(3) COMMENT "退款截止时间" ,
  refunded_at DATETIME(3) COMMENT "退款成功时间" ,
  UNIQUE KEY uq_order_user_activity (user_id,activity_id),
  INDEX ix_order_expiry (status,expires_at),
  INDEX ix_order_sales (status,paid_at,activity_id)
) ENGINE=InnoDB;
-- 列不存在就加列
SET @sonora_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='studio_order' AND index_name='ix_order_sales'),
  'SELECT 1',
  'CREATE INDEX ix_order_sales ON studio_order(status,paid_at,activity_id)'
);
PREPARE sonora_migration FROM @sonora_ddl;
EXECUTE sonora_migration;
DEALLOCATE PREPARE sonora_migration;

SET @sonora_ddl = IF(
        EXISTS(SELECT 1 FROM information_schema.columns
               WHERE table_schema=DATABASE()
                 AND table_name='studio_order'
                 AND column_name='refund_until'),
        'SELECT 1',
        'ALTER TABLE studio_order ADD COLUMN refund_until DATETIME(3)'
                  );
PREPARE sonora_migration FROM @sonora_ddl;
EXECUTE sonora_migration;
DEALLOCATE PREPARE sonora_migration;

SET @sonora_ddl = IF(
        EXISTS(SELECT 1 FROM information_schema.columns
               WHERE table_schema=DATABASE()
                 AND table_name='studio_order'
                 AND column_name='refunded_at'),
        'SELECT 1',
        'ALTER TABLE studio_order ADD COLUMN refunded_at DATETIME(3)'
                  );
PREPARE sonora_migration FROM @sonora_ddl;
EXECUTE sonora_migration;
DEALLOCATE PREPARE sonora_migration;


SELECT RELEASE_LOCK(CONCAT('sonora-orders-',LEFT(SHA2(DATABASE(),256),32)));

CREATE TABLE IF NOT EXISTS studio_consumed_event (
  event_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  consumed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS studio_order_outbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  kind VARCHAR(16) NOT NULL,
  sent TINYINT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uq_order_event (request_id,kind),
  INDEX ix_order_dispatch (sent,retry_at)
) ENGINE=InnoDB;
