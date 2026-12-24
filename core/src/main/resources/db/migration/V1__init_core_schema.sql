CREATE SCHEMA IF NOT EXISTS core;

CREATE TABLE core.property (
    id          UUID PRIMARY KEY,
    code        VARCHAR(32) NOT NULL UNIQUE,
    name        VARCHAR(160) NOT NULL,
    city        VARCHAR(80) NOT NULL,
    timezone    VARCHAR(64) NOT NULL DEFAULT 'UTC',
    currency    CHAR(3) NOT NULL DEFAULT 'USD',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE core.room_type (
    id              UUID PRIMARY KEY,
    property_id     UUID NOT NULL REFERENCES core.property(id),
    code            VARCHAR(32) NOT NULL,
    name            VARCHAR(120) NOT NULL,
    base_capacity   INT NOT NULL CHECK (base_capacity > 0),
    default_supply  INT NOT NULL CHECK (default_supply >= 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (property_id, code)
);

CREATE TABLE core.rate_plan (
    id          UUID PRIMARY KEY,
    property_id UUID NOT NULL REFERENCES core.property(id),
    code        VARCHAR(32) NOT NULL,
    name        VARCHAR(120) NOT NULL,
    refundable  BOOLEAN NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (property_id, code)
);

CREATE TABLE core.rate_day (
    id           UUID PRIMARY KEY,
    room_type_id UUID NOT NULL REFERENCES core.room_type(id),
    rate_plan_id UUID NOT NULL REFERENCES core.rate_plan(id),
    stay_date    DATE NOT NULL,
    price_minor  BIGINT NOT NULL CHECK (price_minor >= 0),
    currency     CHAR(3) NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (room_type_id, rate_plan_id, stay_date)
);

-- Deliberately NO CHECK(available >= 0) so force-accepted OTA bookings can record oversells!
-- Direct bookings & holds enforce availability conditionally inside UPDATE ... WHERE ... >= qty.
CREATE TABLE core.inventory_day (
    id                UUID PRIMARY KEY,
    room_type_id      UUID NOT NULL REFERENCES core.room_type(id),
    stay_date         DATE NOT NULL,
    total_sellable    INT NOT NULL CHECK (total_sellable >= 0),
    confirmed_direct  INT NOT NULL DEFAULT 0 CHECK (confirmed_direct >= 0),
    confirmed_channel INT NOT NULL DEFAULT 0 CHECK (confirmed_channel >= 0),
    held_qty          INT NOT NULL DEFAULT 0 CHECK (held_qty >= 0),
    overbooking_limit INT NOT NULL DEFAULT 0 CHECK (overbooking_limit >= 0),
    min_los           INT NOT NULL DEFAULT 1 CHECK (min_los >= 1),
    stop_sell         BOOLEAN NOT NULL DEFAULT FALSE,
    version           BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (room_type_id, stay_date)
);

CREATE INDEX idx_inventory_room_date ON core.inventory_day (room_type_id, stay_date);

CREATE TABLE core.channel (
    id          UUID PRIMARY KEY,
    code        VARCHAR(32) NOT NULL UNIQUE,
    name        VARCHAR(120) NOT NULL,
    adapter_type VARCHAR(32) NOT NULL,
    active      BOOLEAN NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE core.channel_mapping (
    id                 UUID PRIMARY KEY,
    channel_id         UUID NOT NULL REFERENCES core.channel(id),
    property_id        UUID NOT NULL REFERENCES core.property(id),
    room_type_id       UUID NOT NULL REFERENCES core.room_type(id),
    rate_plan_id       UUID REFERENCES core.rate_plan(id),
    external_room_code VARCHAR(64) NOT NULL,
    external_rate_code VARCHAR(64),
    sync_enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (channel_id, room_type_id),
    UNIQUE (channel_id, external_room_code)
);

CREATE TABLE core.inventory_hold (
    id          UUID PRIMARY KEY,
    property_id UUID NOT NULL REFERENCES core.property(id),
    status      VARCHAR(24) NOT NULL CHECK (status IN ('ACTIVE', 'CONVERTED', 'RELEASED', 'EXPIRED')),
    expires_at  TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_hold_active_expiry ON core.inventory_hold (expires_at) WHERE status = 'ACTIVE';

CREATE TABLE core.inventory_hold_line (
    id           UUID PRIMARY KEY,
    hold_id      UUID NOT NULL REFERENCES core.inventory_hold(id) ON DELETE CASCADE,
    room_type_id UUID NOT NULL REFERENCES core.room_type(id),
    stay_date    DATE NOT NULL,
    qty          INT NOT NULL CHECK (qty > 0),
    UNIQUE (hold_id, room_type_id, stay_date)
);

CREATE TABLE core.reservation (
    id                UUID PRIMARY KEY,
    confirmation_code VARCHAR(24) NOT NULL UNIQUE,
    property_id       UUID NOT NULL REFERENCES core.property(id),
    source            VARCHAR(16) NOT NULL CHECK (source IN ('DIRECT', 'CHANNEL')),
    channel_id        UUID REFERENCES core.channel(id),
    hold_id           UUID REFERENCES core.inventory_hold(id),
    guest_ref         VARCHAR(120) NOT NULL,
    status            VARCHAR(24) NOT NULL CHECK (status IN ('CONFIRMED', 'CANCELLED')),
    version           BIGINT NOT NULL DEFAULT 1,
    total_minor       BIGINT NOT NULL DEFAULT 0 CHECK (total_minor >= 0),
    currency          CHAR(3) NOT NULL DEFAULT 'USD',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_reservation_property_status ON core.reservation (property_id, status, created_at DESC);

CREATE TABLE core.reservation_line (
    id               UUID PRIMARY KEY,
    reservation_id   UUID NOT NULL REFERENCES core.reservation(id) ON DELETE CASCADE,
    room_type_id     UUID NOT NULL REFERENCES core.room_type(id),
    rate_plan_id     UUID REFERENCES core.rate_plan(id),
    stay_date        DATE NOT NULL,
    qty              INT NOT NULL CHECK (qty > 0),
    unit_price_minor BIGINT NOT NULL CHECK (unit_price_minor >= 0),
    currency         CHAR(3) NOT NULL,
    UNIQUE (reservation_id, room_type_id, stay_date)
);

CREATE TABLE core.reservation_event (
    id             UUID PRIMARY KEY,
    reservation_id UUID NOT NULL REFERENCES core.reservation(id) ON DELETE CASCADE,
    event_kind     VARCHAR(40) NOT NULL,
    actor          VARCHAR(80) NOT NULL,
    details        JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_reservation_event_res ON core.reservation_event (reservation_id, created_at);

CREATE TABLE core.inbound_message (
    id                      UUID PRIMARY KEY,
    channel_id              UUID NOT NULL REFERENCES core.channel(id),
    external_event_id       VARCHAR(128) NOT NULL,
    external_reservation_id VARCHAR(128) NOT NULL,
    external_revision       BIGINT NOT NULL CHECK (external_revision >= 1),
    event_type              VARCHAR(16) NOT NULL CHECK (event_type IN ('CREATE', 'MODIFY', 'CANCEL')),
    payload_hash            VARCHAR(64) NOT NULL,
    raw_payload             JSONB NOT NULL,
    status                  VARCHAR(24) NOT NULL CHECK (status IN ('PENDING', 'PROCESSED', 'STALE_IGNORED', 'CONFLICT', 'QUARANTINED')),
    error_reason            TEXT,
    received_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at            TIMESTAMPTZ,
    UNIQUE (channel_id, external_event_id)
);

CREATE INDEX idx_inbound_pending ON core.inbound_message (received_at) WHERE status = 'PENDING';

-- reservation_id is NULLABLE to support cancel-before-create tombstones!
CREATE TABLE core.channel_reservation (
    id                      UUID PRIMARY KEY,
    channel_id              UUID NOT NULL REFERENCES core.channel(id),
    external_reservation_id VARCHAR(128) NOT NULL,
    reservation_id          UUID REFERENCES core.reservation(id),
    highest_revision        BIGINT NOT NULL CHECK (highest_revision >= 1),
    status                  VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'CANCELLED')),
    last_payload_hash       VARCHAR(64) NOT NULL,
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (channel_id, external_reservation_id)
);

CREATE TABLE core.oversell_incident (
    id              UUID PRIMARY KEY,
    reservation_id  UUID REFERENCES core.reservation(id),
    channel_id      UUID REFERENCES core.channel(id),
    room_type_id    UUID REFERENCES core.room_type(id),
    stay_date       DATE,
    incident_type   VARCHAR(32) NOT NULL CHECK (incident_type IN ('OVERSELL', 'PAYLOAD_CONFLICT')),
    deficit_qty     INT NOT NULL DEFAULT 0,
    status          VARCHAR(24) NOT NULL CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED')),
    resolution_type VARCHAR(32),
    resolution_note TEXT,
    resolved_by     VARCHAR(80),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ
);

CREATE INDEX idx_incident_open ON core.oversell_incident (status, created_at DESC);

CREATE TABLE core.idempotency_key (
    scope           VARCHAR(64) NOT NULL,
    idem_key        VARCHAR(128) NOT NULL,
    request_hash    VARCHAR(64) NOT NULL,
    status          VARCHAR(24) NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_status INT,
    response_body   JSONB,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (scope, idem_key)
);

CREATE TABLE core.outbox_event (
    id             UUID PRIMARY KEY,
    aggregate_type VARCHAR(48) NOT NULL,
    aggregate_id   VARCHAR(128) NOT NULL,
    event_type     VARCHAR(64) NOT NULL,
    topic          VARCHAR(128) NOT NULL,
    partition_key  VARCHAR(128) NOT NULL,
    headers        JSONB NOT NULL DEFAULT '{}'::jsonb,
    payload        JSONB NOT NULL,
    status         VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'PUBLISHED')),
    attempts       INT NOT NULL DEFAULT 0,
    last_error     TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);

CREATE INDEX idx_outbox_pending ON core.outbox_event (created_at, id) WHERE status = 'PENDING';
