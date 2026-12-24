CREATE SCHEMA IF NOT EXISTS distribution;

-- Isolated schema owned solely by nexus-distribution (no cross-writes with core.*)
CREATE TABLE distribution.processed_event (
    consumer_name VARCHAR(64) NOT NULL,
    event_id      UUID NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);

CREATE TABLE distribution.channel_sync_state (
    channel_code      VARCHAR(32) NOT NULL,
    room_type_id      UUID NOT NULL,
    stay_date         DATE NOT NULL,
    property_id       UUID NOT NULL,
    desired_version   BIGINT NOT NULL,
    desired_available INT NOT NULL,
    desired_min_los   INT NOT NULL DEFAULT 1,
    desired_stop_sell BOOLEAN NOT NULL DEFAULT FALSE,
    acked_version     BIGINT NOT NULL DEFAULT 0,
    sync_status       VARCHAR(16) NOT NULL CHECK (sync_status IN ('SYNCED', 'PENDING', 'RETRYING', 'DEAD')),
    attempt_count     INT NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until       TIMESTAMPTZ,
    last_error        TEXT,
    last_synced_at    TIMESTAMPTZ,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (channel_code, room_type_id, stay_date)
);

CREATE INDEX idx_sync_due ON distribution.channel_sync_state (channel_code, next_attempt_at)
    WHERE sync_status IN ('PENDING', 'RETRYING');

CREATE TABLE distribution.dead_letter_item (
    id              UUID PRIMARY KEY,
    channel_code    VARCHAR(32) NOT NULL,
    room_type_id    UUID,
    stay_date       DATE,
    target_version  BIGINT,
    reason_code     VARCHAR(32) NOT NULL CHECK (reason_code IN ('MAX_RETRIES', 'NON_RETRYABLE', 'POISON_EVENT')),
    error_message   TEXT,
    payload         JSONB NOT NULL,
    status          VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'REPLAYED', 'DISMISSED')),
    replayed_by     VARCHAR(80),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at     TIMESTAMPTZ
);

CREATE INDEX idx_dlq_open ON distribution.dead_letter_item (status, created_at DESC);

CREATE TABLE distribution.reconciliation_run (
    id             UUID PRIMARY KEY,
    channel_code   VARCHAR(32) NOT NULL,
    status         VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    checked_count  INT NOT NULL DEFAULT 0,
    drift_count    INT NOT NULL DEFAULT 0,
    repaired_count INT NOT NULL DEFAULT 0,
    error_message  TEXT,
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at    TIMESTAMPTZ
);

CREATE TABLE distribution.reconciliation_discrepancy (
    id                UUID PRIMARY KEY,
    run_id            UUID NOT NULL REFERENCES distribution.reconciliation_run(id) ON DELETE CASCADE,
    room_type_id      UUID NOT NULL,
    stay_date         DATE NOT NULL,
    core_version      BIGINT NOT NULL,
    core_available    INT NOT NULL,
    channel_available INT,
    action            VARCHAR(24) NOT NULL CHECK (action IN ('REPAIRED', 'SKIPPED_STALE', 'CHANNEL_ERROR')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
