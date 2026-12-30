# 03 — Data model

> This is the target design. For what exists today, see [Status](../README.md#status).

Two schemas in one PostgreSQL instance. The separation is logical, not physical —
see [`02-architecture.md`](02-architecture.md) for why.

```mermaid
erDiagram
    BANK_CONNECTION ||--o{ ACCOUNT : "exposes"
    ACCOUNT ||--o{ RAW_TRANSACTION : "holds"
    ACCOUNT ||--o| ACCOUNT_SUMMARY : "summarised in"
    RAW_TRANSACTION ||--o{ OUTBOX : "emits"
    RAW_TRANSACTION ||--o| CATEGORIZED_TRANSACTION : "projects to"
    CATEGORIZED_TRANSACTION }o--o| CATEGORY_OVERRIDE : "overridden by"
    MERCHANT_RULE }o--o{ CATEGORIZED_TRANSACTION : "assigns category to"

    BANK_CONNECTION {
        uuid id PK
        text provider_id
        text access_token_encrypted
        text refresh_token_encrypted
        timestamptz access_token_expires_at
        timestamptz consent_expires_at
        text status
        timestamptz created_at
    }

    ACCOUNT {
        uuid id PK
        uuid connection_id FK
        text truelayer_account_id
        text display_name
        char3 currency
        text cadence_tier
        timestamptz next_poll_at
        timestamptz settled_watermark
        timestamptz last_successful_poll_at
        int consecutive_failures
    }

    RAW_TRANSACTION {
        uuid id PK
        uuid account_id FK
        text dedup_key UK
        text provider_transaction_id
        text truelayer_transaction_id
        text status
        bigint amount_minor
        char3 currency
        timestamptz booked_at
        text description
        text merchant_name
        text provider_category
        jsonb provider_payload
        uuid settled_by FK
        timestamptz first_seen_at
        timestamptz last_seen_at
    }

    OUTBOX {
        bigint id PK
        uuid aggregate_id
        text event_type
        jsonb payload
        timestamptz created_at
        timestamptz published_at
    }

    CATEGORIZED_TRANSACTION {
        uuid id PK
        uuid account_id
        text dedup_key UK
        bigint amount_minor
        char3 currency
        timestamptz booked_at
        text description
        text merchant_name
        text status
        text category
        text category_source
        timestamptz projected_at
    }

    MERCHANT_RULE {
        bigint id PK
        text pattern
        text match_type
        text category
        int priority
    }

    CATEGORY_OVERRIDE {
        text dedup_key PK
        text category
        timestamptz created_at
    }

    ACCOUNT_SUMMARY {
        uuid account_id PK
        text display_name
        char3 currency
        text connection_status
        text cadence_tier
        timestamptz last_synced_at
        timestamptz consent_expires_at
    }
```

---

## `write_model` — what the bank told us

This schema is append-mostly and is the source of truth. Nothing in here is ever
derived from our own logic.

### `bank_connection`

One row per bank the user has connected.

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `uuid` PK | |
| `provider_id` | `text` | TrueLayer's identifier for the bank, e.g. `ob-monzo` |
| `access_token_encrypted` | `text` | AES-GCM ciphertext. Never logged. |
| `refresh_token_encrypted` | `text` | Rotated on every refresh — see [`04-ingestion.md`](04-ingestion.md) |
| `access_token_expires_at` | `timestamptz` | Typically ~1 hour out |
| `consent_expires_at` | `timestamptz` | Grant time + 90 days. **Independent of token expiry.** |
| `status` | `text` | `ACTIVE` / `EXPIRED` / `REVOKED` / `ERROR` |
| `created_at` | `timestamptz` | |

The two expiry columns are separate on purpose and confusing them is the classic
Open Banking bug. A valid access token proves nothing about consent still being
live.

### `account`

One row per account exposed by a connection. This table carries all polling state.

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `uuid` PK | Our identifier |
| `connection_id` | `uuid` FK | |
| `truelayer_account_id` | `text` | Their identifier |
| `display_name` | `text` | e.g. "Current Account" |
| `currency` | `char(3)` | ISO 4217 |
| `cadence_tier` | `text` | `ACTIVE` / `DORMANT` — drives poll frequency |
| `next_poll_at` | `timestamptz` | **The scheduler reads only this.** Per-account cadence lives here. |
| `settled_watermark` | `timestamptz` | Newest settled transaction seen. Basis for the incremental `from` parameter. |
| `last_successful_poll_at` | `timestamptz` | Copied to `account_summary` for the UI's "last synced" |
| `consecutive_failures` | `int` | Drives exponential backoff |

Index: `(next_poll_at)` — the scheduler's only lookup.

### `raw_transaction`

The important table. One row per distinct transaction we have ever seen.

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `uuid` PK | |
| `account_id` | `uuid` FK | |
| `dedup_key` | `text` **UNIQUE** per account | See below. This is the load-bearing column. |
| `provider_transaction_id` | `text` nullable | The bank's own ID, when supplied |
| `truelayer_transaction_id` | `text` nullable | TrueLayer's ID. **Not treated as stable.** |
| `status` | `text` | `PENDING` / `SETTLED` / `DROPPED` |
| `amount_minor` | `bigint` | Integer minor units. See "Money" below. |
| `currency` | `char(3)` | |
| `booked_at` | `timestamptz` | Transaction timestamp from the provider |
| `description` | `text` | Raw provider description |
| `merchant_name` | `text` nullable | Provider-supplied when available |
| `provider_category` | `text` nullable | TrueLayer's own classification, used as a fallback |
| `provider_payload` | `jsonb` | **The complete untouched response object.** |
| `settled_by` | `uuid` FK nullable | On a `DROPPED` pending row, points at the settled row that replaced it |
| `first_seen_at` | `timestamptz` | |
| `last_seen_at` | `timestamptz` | Updated every time we see it again |

Keeping `provider_payload` in full is cheap and repeatedly useful: when a field
turns out to matter later, the history is already there and does not need
re-fetching from an API that only retains so much.

Indexes: `(account_id, dedup_key)` unique, `(account_id, booked_at desc)`,
`(status)` partial on `PENDING`.

### `outbox`

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `bigserial` PK | Monotonic — preserves publish order |
| `aggregate_id` | `uuid` | The `account_id`. Becomes the Kafka partition key. |
| `event_type` | `text` | `TransactionIngested` / `TransactionSettled` / `TransactionDropped` |
| `payload` | `jsonb` | The serialised event |
| `created_at` | `timestamptz` | |
| `published_at` | `timestamptz` nullable | `NULL` means not yet published |

Index: partial on `(id) WHERE published_at IS NULL` — keeps the poller's query
cheap regardless of how large the table grows.

---

## `read_model` — what we concluded

`categorized_transaction` is derived and can be dropped and rebuilt from the write side.
`merchant_rule` and `category_override` cannot: they are inputs to that rebuild.

### `categorized_transaction`

The projection the dashboard reads. Denormalised on purpose: it carries the fields
the UI needs so that no join back to `write_model` is ever required.

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `uuid` PK | |
| `account_id` | `uuid` | Not a foreign key — different schema, deliberately uncoupled |
| `dedup_key` | `text` **UNIQUE** | The idempotency key for the upsert. Unique across all accounts here, but per account in `raw_transaction`; revisit before adding a second bank. |
| `amount_minor` | `bigint` | |
| `currency` | `char(3)` | |
| `booked_at` | `timestamptz` | |
| `description` | `text` | |
| `merchant_name` | `text` nullable | |
| `status` | `text` | `PENDING` / `SETTLED` — the UI shows pending differently |
| `category` | `text` | The assigned category |
| `category_source` | `text` | `RULE` / `PROVIDER` / `MANUAL` / `UNCATEGORIZED` |
| `projected_at` | `timestamptz` | When this row was last written |

Indexes: `(booked_at desc)`, `(category, booked_at)`.

`category_source` exists so the UI can be honest about *why* something was
categorised the way it was, and so you can measure rule coverage — the fraction of
transactions still landing on `UNCATEGORIZED` is the metric that tells you whether
the lookup table is good enough yet.

### `merchant_rule`

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `bigserial` PK | |
| `pattern` | `text` | The string to match |
| `match_type` | `text` | `EXACT` / `CONTAINS` / `REGEX` |
| `category` | `text` | |
| `priority` | `int` | Lower wins. Lets a specific rule beat a general one. |

### `category_override`

| Column | Type | Notes |
| --- | --- | --- |
| `dedup_key` | `text` PK | |
| `category` | `text` | |
| `created_at` | `timestamptz` | |

Separate from `categorized_transaction` for one specific reason: **a replay must
not wipe the user's manual corrections.** Because overrides live in their own
table, rebuilding the projection re-reads them and re-applies them. If the override
were a column on the projection row, a rebuild would silently destroy it.

### `account_summary`

One row per account, written by `ingestion-service`, so `query-api` never has to read
`write_model`.

| Column | Type | Notes |
| --- | --- | --- |
| `account_id` | `uuid` PK | |
| `display_name` | `text` | |
| `currency` | `char(3)` | |
| `connection_status` | `text` | Copied from `bank_connection.status` |
| `cadence_tier` | `text` | |
| `last_synced_at` | `timestamptz` nullable | Copied from `account.last_successful_poll_at` |
| `consent_expires_at` | `timestamptz` nullable | |

---

## Money

Two rules, both non-negotiable.

**1. Integer minor units, never floating point.** `amount_minor BIGINT` holds
pence, not pounds. `£12.34` is `1234`. Binary floating point cannot represent
`0.1` exactly, and summing thousands of transactions accumulates visible error.
`BigDecimal` would also be correct; integers are chosen because they serialise
unambiguously to JSON, which floats and decimals do not.

**2. An amount is meaningless without its currency.** `amount_minor` and
`currency` always travel together, in the database, in the event schema, and in
every API response. The number of minor units per major unit is not universally
100 (JPY has none) so the currency code is required to render a value at all.

**Sign convention:** negative is money leaving the account, positive is money
arriving. Spend analytics therefore filter `amount_minor < 0` and negate for
display.

> **To verify against the sandbox:** whether TrueLayer's `amount` is already signed
> this way, or whether direction must be derived from `transaction_type`. Normalise
> to our convention at the ingestion boundary either way — this is exactly the kind
> of provider detail that should not leak past `ingestion-service`.

Foreign currency transactions carry both the original amount and the
account-currency amount. We store the account-currency amount in `amount_minor`
and keep the original in `provider_payload`.

---

## The dedup key

Polling with overlapping windows means the same transaction arrives repeatedly.
Everything downstream depends on recognising it. Resolution is in strict priority
order:

```mermaid
flowchart TB
    A[Transaction from TrueLayer] --> B{provider_transaction_id<br/>present?}
    B -->|Yes| C["dedup_key = 'ptx:' + provider_transaction_id"]
    B -->|No| D{normalised_provider_<br/>transaction_id present?}
    D -->|Yes| E["dedup_key = 'nrm:' + normalised_provider_transaction_id"]
    D -->|No| F["dedup_key = 'syn:' + sha256(<br/>account_id, booked_at date,<br/>amount_minor, currency,<br/>normalise(description))"]
    C --> G[UPSERT ON CONFLICT dedup_key]
    E --> G
    F --> G
    style C fill:#22543d,color:#fff
    style E fill:#22543d,color:#fff
    style F fill:#744210,color:#fff
```

`normalise(description)` upper-cases, collapses whitespace, and strips trailing
reference numbers, which some banks vary between reads of the same transaction.

The synthetic key (amber above) is a heuristic and can theoretically collide —
two identical-amount payments to the same merchant on the same day would produce
one row. That is a **known, accepted limitation**, applying only to pending
transactions that lack any provider ID. It resolves itself when the transactions
settle and acquire real IDs.

**TrueLayer's own `transaction_id` is deliberately not used as the dedup key.** It
is not guaranteed stable across calls, particularly as a transaction moves from
pending to settled. Building deduplication on an unstable identifier is the most
common way this class of system develops duplicate rows. It is stored for
debugging, and nothing depends on it.

The pending-to-settled transition is handled in [`04-ingestion.md`](04-ingestion.md).
