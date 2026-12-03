CREATE TABLE IF NOT EXISTS studio_campaign (
    id CHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    brief TEXT NOT NULL,
    revision INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY ix_campaign_owner (user_id,created_at)
);

CREATE TABLE IF NOT EXISTS studio_campaign_draft (
    id CHAR(36) PRIMARY KEY,
    campaign_id CHAR(36) NOT NULL,
    base_revision INT NOT NULL,
    revision INT NULL,
    scope VARCHAR(8) NOT NULL,
    plan JSON NOT NULL,
    image_id CHAR(36) NULL,
    audio_id CHAR(36) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_campaign_revision (campaign_id,revision),
    FOREIGN KEY (campaign_id) REFERENCES studio_campaign(id),
    FOREIGN KEY (image_id) REFERENCES studio_work(id),
    FOREIGN KEY (audio_id) REFERENCES studio_work(id)
);
