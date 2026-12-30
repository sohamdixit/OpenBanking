-- Single Postgres instance, two logical schemas.
-- Mounted into postgres via /docker-entrypoint-initdb.d so tables exist before
-- any service connects. It only runs on an empty volume: after changing it, run
-- `docker compose down -v` (this deletes local data).

CREATE SCHEMA IF NOT EXISTS write_model;
CREATE SCHEMA IF NOT EXISTS read_model;

-- ---------------------------------------------------------------------------
-- write_model  — what the bank told us
-- ---------------------------------------------------------------------------

CREATE TABLE write_model.bank_connection (
    id                        UUID PRIMARY KEY,
    customer_id               UUID NOT NULL,
    provider_id               TEXT NOT NULL,
    access_token_encrypted    TEXT,
    refresh_token_encrypted   TEXT,
    access_token_expires_at   TIMESTAMPTZ,
    consent_expires_at        TIMESTAMPTZ,
    status                    TEXT NOT NULL DEFAULT 'ACTIVE',
    created_at                TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE write_model.account (
    id                        UUID PRIMARY KEY,
    connection_id             UUID NOT NULL REFERENCES write_model.bank_connection(id),
    truelayer_account_id      TEXT NOT NULL,
    display_name              TEXT NOT NULL,
    currency                  CHAR(3) NOT NULL,
    cadence_tier              TEXT NOT NULL DEFAULT 'ACTIVE',
    next_poll_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    settled_watermark         TIMESTAMPTZ,
    last_successful_poll_at   TIMESTAMPTZ,
    consecutive_failures      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_account_next_poll ON write_model.account (next_poll_at);

CREATE TABLE write_model.raw_transaction (
    id                        UUID PRIMARY KEY,
    account_id                UUID NOT NULL REFERENCES write_model.account(id),
    dedup_key                 TEXT NOT NULL,
    provider_transaction_id   TEXT,
    truelayer_transaction_id  TEXT,
    status                    TEXT NOT NULL,
    amount_minor              BIGINT NOT NULL,
    currency                  CHAR(3) NOT NULL,
    booked_at                 TIMESTAMPTZ NOT NULL,
    description               TEXT NOT NULL,
    merchant_name             TEXT,
    provider_category         TEXT,
    provider_payload          JSONB,
    settled_by                UUID REFERENCES write_model.raw_transaction(id),
    first_seen_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_raw_txn_account_dedup UNIQUE (account_id, dedup_key)
);
CREATE INDEX idx_raw_txn_booked ON write_model.raw_transaction (account_id, booked_at DESC);
CREATE INDEX idx_raw_txn_pending ON write_model.raw_transaction (status) WHERE status = 'PENDING';

CREATE TABLE write_model.outbox (
    id            BIGSERIAL PRIMARY KEY,
    aggregate_id  UUID NOT NULL,
    event_type    TEXT NOT NULL,
    payload       JSONB NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON write_model.outbox (id) WHERE published_at IS NULL;

-- ---------------------------------------------------------------------------
-- read_model  — what we concluded
-- ---------------------------------------------------------------------------

CREATE TABLE read_model.categorized_transaction (
    id               UUID PRIMARY KEY,
    customer_id      UUID NOT NULL,
    account_id       UUID NOT NULL,
    dedup_key        TEXT NOT NULL,
    amount_minor     BIGINT NOT NULL,
    currency         CHAR(3) NOT NULL,
    booked_at        TIMESTAMPTZ NOT NULL,
    description      TEXT NOT NULL,
    merchant_name    TEXT,
    status           TEXT NOT NULL,
    category         TEXT NOT NULL,
    category_source  TEXT NOT NULL,
    projected_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_cat_txn_account_dedup UNIQUE (account_id, dedup_key)
);
CREATE INDEX idx_cat_txn_booked ON read_model.categorized_transaction (customer_id, booked_at DESC);

CREATE TABLE read_model.merchant_rule (
    id          BIGSERIAL PRIMARY KEY,
    pattern     TEXT NOT NULL,
    match_type  TEXT NOT NULL,
    category    TEXT NOT NULL,
    priority    INT NOT NULL
);

CREATE TABLE read_model.category_override (
    account_id  UUID NOT NULL,
    dedup_key   TEXT NOT NULL,
    category    TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, dedup_key)
);

-- A small read-side projection of account/connection state, so query-api never
-- has to touch write_model.
CREATE TABLE read_model.account_summary (
    account_id          UUID PRIMARY KEY,
    customer_id         UUID NOT NULL,
    display_name        TEXT NOT NULL,
    currency            CHAR(3) NOT NULL,
    connection_status   TEXT NOT NULL,
    cadence_tier        TEXT NOT NULL,
    last_synced_at      TIMESTAMPTZ,
    consent_expires_at  TIMESTAMPTZ
);

-- ---------------------------------------------------------------------------
-- Seed merchant rules (lower priority wins)
-- ---------------------------------------------------------------------------
INSERT INTO read_model.merchant_rule (pattern, match_type, category, priority) VALUES
    ('TESCO',       'CONTAINS', 'Groceries',     100),
    ('SAINSBURY',   'CONTAINS', 'Groceries',     100),
    ('ASDA',        'CONTAINS', 'Groceries',     100),
    ('LIDL',        'CONTAINS', 'Groceries',     100),
    ('ALDI',        'CONTAINS', 'Groceries',     100),
    ('WAITROSE',    'CONTAINS', 'Groceries',     100),
    ('MORRISONS',   'CONTAINS', 'Groceries',     100),
    ('CO-OP',       'CONTAINS', 'Groceries',     100),
    ('TFL',         'CONTAINS', 'Transport',     100),
    ('TRAINLINE',   'CONTAINS', 'Transport',     100),
    ('UBER',        'CONTAINS', 'Transport',     150),
    ('TRAINS',      'CONTAINS', 'Transport',     150),
    ('AMZN',        'CONTAINS', 'Shopping',      200),
    ('AMAZON',      'CONTAINS', 'Shopping',      200),
    ('ARGOS',       'CONTAINS', 'Shopping',      200),
    ('APPLE.COM',   'CONTAINS', 'Shopping',      200),
    ('H&M',         'CONTAINS', 'Shopping',      200),
    ('PRET',        'CONTAINS', 'Eating Out',    120),
    ('MCDONALD',    'CONTAINS', 'Eating Out',    120),
    ('DELIVEROO',   'CONTAINS', 'Eating Out',    120),
    ('STARBUCKS',   'CONTAINS', 'Eating Out',    120),
    ('COSTA',       'CONTAINS', 'Eating Out',    120),
    ('GREGGS',      'CONTAINS', 'Eating Out',    120),
    ('NANDOS',      'CONTAINS', 'Eating Out',    120),
    ('NETFLIX',     'CONTAINS', 'Entertainment', 130),
    ('SPOTIFY',     'CONTAINS', 'Entertainment', 130),
    ('DISNEY',      'CONTAINS', 'Entertainment', 130),
    ('BRITISH GAS', 'CONTAINS', 'Bills',         110),
    ('THAMES WATER','CONTAINS', 'Bills',         110),
    ('VODAFONE',    'CONTAINS', 'Bills',         110),
    ('EE ',         'CONTAINS', 'Bills',         110),
    ('BOOTS',       'CONTAINS', 'Health',        140),
    ('PUREGYM',     'CONTAINS', 'Health',        140),
    ('SALARY',      'CONTAINS', 'Income',         90);
