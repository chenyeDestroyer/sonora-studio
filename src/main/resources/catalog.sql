CREATE TABLE IF NOT EXISTS studio_user (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 username VARCHAR(48) NOT NULL UNIQUE,
 password_hash VARCHAR(100) NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS studio_wallet (
 user_id BIGINT PRIMARY KEY,
 credits INT NOT NULL DEFAULT 0,
 CHECK (credits >= 0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS studio_activity (
 id BIGINT PRIMARY KEY,
 title VARCHAR(120) NOT NULL, stock INT NOT NULL, starts_at DATETIME(3) NOT NULL,
 ends_at DATETIME(3) NOT NULL, credits INT NOT NULL, version BIGINT NOT NULL DEFAULT 1,
 CHECK (stock >= 0), CHECK (credits > 0)
) ENGINE=InnoDB;
INSERT IGNORE INTO studio_activity(id,title,stock,starts_at,ends_at,credits,version)
VALUES(1,'声绘首发 · 20 点创作包',5000,'2025-01-01','2030-12-31',20,1);
CREATE TABLE IF NOT EXISTS studio_catalog_event (
 seq BIGINT PRIMARY KEY AUTO_INCREMENT, activity_id BIGINT NOT NULL, version BIGINT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS studio_catalog_listing (activity_id BIGINT PRIMARY KEY) ENGINE=InnoDB;
INSERT IGNORE INTO studio_catalog_listing(activity_id) VALUES(1);
