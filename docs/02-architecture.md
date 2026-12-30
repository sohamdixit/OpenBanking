# 02 — Architecture

> This is the target design. For what exists today, see [Status](../README.md#status).

## The whole system on one page

```mermaid
flowchart TB
    subgraph External
        TL[TrueLayer Data API]
    end

    subgraph Services
        ING["ingestion-service<br/><i>owns tokens, polling, raw truth</i>"]
        CAT["categorization-service<br/><i>Kafka consumer, projection builder</i>"]
        API["query-api<br/><i>thin read layer</i>"]
    end

    subgraph Kafka
        TOPIC[("topic: transactions<br/>key = account_id")]
    end

    subgraph PostgreSQL
        WRITE[("schema: write_model<br/>bank_connection, account,<br/>raw_transaction, outbox")]
        READ[("schema: read_model<br/>categorized_transaction,<br/>merchant_rule, category_override,<br/>account_summary")]
    end

    FE[React frontend]

    TL -->|"poll (HTTPS)"| ING
    ING -->|"write raw txn + outbox row<br/>in ONE transaction"| WRITE
    ING -->|"outbox poller publishes"| TOPIC
    TOPIC -->|consume| CAT
    CAT -->|"read rules, upsert projection"| READ
    API -->|"read, save overrides"| READ
    ING -->|"account_summary"| READ
    FE -->|"reads: transactions, analytics"| API
    FE -->|"writes: connect bank, trigger sync"| ING

    style WRITE fill:#2d3748,color:#fff
    style READ fill:#2d3748,color:#fff
    style TOPIC fill:#553c9a,color:#fff
```

## The three services

### `ingestion-service`

**Owns:** bank connections, OAuth tokens, the polling schedule, and the raw
transaction record.

**Responsibilities**
- Serves the OAuth connect flow (`/connect/start`, `/connect/callback`).
- Stores and refreshes tokens; tracks the 90-day consent expiry.
- Runs the scheduler that decides which accounts are due a poll.
- Calls TrueLayer, deduplicates the response, and writes `raw_transaction` rows.
- Writes outbox rows in the same database transaction as the raw rows.
- Runs the outbox poller that publishes to Kafka.
- Exposes a replay endpoint that re-publishes history.
- Maintains `read_model.account_summary`, so `query-api` can show sync state without
  reading `write_model`.

**Does not:** categorise anything, or serve the dashboard.

This is the only service that talks to TrueLayer, and the only one that holds
credentials. That containment is deliberate.

### `categorization-service`

**Owns:** the transaction projection in the read model.

**Responsibilities**
- Consumes the `transactions` topic.
- Applies merchant rules to assign a category.
- Respects manual overrides.
- Upserts into `read_model.categorized_transaction`.

**Does not:** talk to TrueLayer, or serve HTTP traffic beyond a health endpoint.

The same event, rules and overrides always give the same projection row. That is what
makes replay safe.

### `query-api`

**Owns:** manual category overrides. Otherwise it is deliberately stateless and
logic-free.

**Responsibilities**
- Serves the dashboard: transaction list, spend-by-category, spend-over-time.
- Accepts manual re-categorisation and writes a `category_override` row.
- Uses `read_model` only. It never queries `write_model`.

If you find yourself putting business logic here, it belongs in
`categorization-service` instead.

## Why these pieces — honestly

This section exists because "we used Kafka and CQRS" is not an architecture
justification, and being unable to defend a choice is worse than not making it.

### Why Kafka

At this volume — a few dozen transactions a day, one producer, one consumer —
Kafka's headline benefits (throughput, many independent consumer groups,
backpressure) are **not exercised**. A database table and a scheduled job would be
functionally equivalent.

Kafka is here because building an event-driven pipeline is a goal of this project. It
also decouples the services: ingestion keeps working while categorisation is down, and
the events wait in the topic.

Replay is **not** the reason. It works because `raw_transaction` keeps the full
history; Kafka only carries the re-published events. See
[`05-events-and-consumers.md`](05-events-and-consumers.md) and ADR-003 in
[`08-decisions.md`](08-decisions.md).

### Why CQRS — and what it is *not* for

It is **not** for query performance. `SELECT category, SUM(amount) FROM ... GROUP BY
category` over a few thousand indexed rows returns in under a millisecond.
Pre-computing aggregates would solve a problem that does not exist here, so we
don't: aggregates are computed on read with plain SQL.

The separation is justified on **provenance** instead:

| Write side (`write_model`) | Read side (`read_model`) |
| --- | --- |
| What the bank actually told us | What we concluded from it |
| Rows are updated as the bank changes them, never deleted | Projection is rebuilt at will |
| Source of truth | Derived, except rules and overrides |
| Loss is unrecoverable | Losing the projection costs one replay |

That distinction is genuinely useful. If a category looks wrong, you can always go
back to the untouched provider payload and see exactly what arrived. Keeping
derived data structurally separate from received data is worth doing at any scale.

### Why Postgres for both sides

One technology, one backup story, one set of operational knowledge. Two schemas in
one instance gives the logical separation without a second database to run.

A dedicated analytics store (ClickHouse, DuckDB) would be the right answer at
volumes hundreds of times larger. Here it would be a second technology bought with
no return. Recorded in [`08-decisions.md`](08-decisions.md).

### Why three services

Two would be defensible — ingestion and categorisation could share a process. Three
is chosen because the boundaries are genuinely different:

- Different failure modes (network flakiness vs. logic bugs).
- Different scaling triggers (accounts vs. events).
- Different blast radius on credentials — only one service can reach TrueLayer.

The cost is real: three builds, three images, three sets of config. It is accepted
because understanding the seams is a goal of the project.

## The end-to-end flow

From a transaction happening at the bank to a bar appearing on a chart:

```mermaid
sequenceDiagram
    autonumber
    participant Bank
    participant TL as TrueLayer
    participant SCH as "Scheduler<br/>in ingestion-service"
    participant ING as ingestion-service
    participant DB as Postgres<br/>write_model
    participant OBX as "Outbox poller<br/>in ingestion-service"
    participant K as Kafka<br/>transactions
    participant CAT as categorization-service
    participant RM as Postgres<br/>read_model
    participant API as query-api
    participant FE as React

    Bank->>TL: Card payment posts to account
    Note over SCH: Runs every 60s, picks accounts<br/>where next_poll_at <= now()
    SCH->>ING: Account 123 is due
    ING->>TL: GET /transactions?from=watermark-3d&to=now
    TL-->>ING: Transaction list (may include known ones)
    ING->>ING: Resolve dedup key per transaction
    ING->>DB: BEGIN
    ING->>DB: UPSERT raw_transaction (new + changed only)
    ING->>DB: INSERT outbox row per changed transaction
    ING->>DB: UPDATE account watermark + next_poll_at
    ING->>DB: COMMIT
    Note over ING,DB: One transaction. Either all of it<br/>lands or none of it does.

    OBX->>DB: SELECT unpublished FOR UPDATE SKIP LOCKED
    OBX->>K: Publish TransactionIngested (key = account_id)
    OBX->>DB: Mark outbox row published

    K->>CAT: Deliver event
    CAT->>RM: Look up merchant rules + overrides
    CAT->>RM: UPSERT categorized_transaction
    Note over CAT,RM: Idempotent. Redelivery is harmless.

    FE->>API: GET /api/analytics/spend-by-category
    API->>RM: SELECT ... GROUP BY category
    RM-->>API: Aggregates
    API-->>FE: JSON
```

## The dual-write problem, and the outbox

The single most important structural detail in the diagram above is that
`ingestion-service` **does not publish to Kafka directly**.

If it did, you would have a dual write:

```mermaid
flowchart LR
    A[Write to Postgres] -->|"succeeds"| B[Publish to Kafka]
    B -->|"fails"| C["Postgres has the transaction.<br/>Kafka does not.<br/>Read model never sees it.<br/>Nothing reports an error."]
    style C fill:#742a2a,color:#fff
```

There is no ordering of those two writes that is safe. Publish-then-write loses the
database row on a crash; write-then-publish loses the event.

The **transactional outbox** removes the problem by making it a single write:

```mermaid
flowchart LR
    subgraph TX["ONE database transaction"]
        A[INSERT raw_transaction]
        B[INSERT outbox row]
    end
    TX --> C[Outbox poller reads unpublished rows]
    C --> D[Publish to Kafka]
    D --> E[Mark row published]
    E -.->|"crash before this?<br/>row republishes"| C
    style TX fill:#22543d,color:#fff
```

If the poller crashes after publishing but before marking the row, the event is
delivered twice. That is fine, and it is why every consumer downstream must be
idempotent — which they are, because they upsert by a stable key.

This gives **at-least-once** delivery. Exactly-once is not attempted; it is a much
harder guarantee and idempotent consumers make it unnecessary.

## Deployment topology (Docker Compose)

```mermaid
flowchart TB
    subgraph compose["docker compose"]
        direction TB
        PG[("postgres:16<br/>:5432")]
        KAFKA["kafka<br/>:9092"]
        KUI["kafka-ui<br/>:8090"]
        I["ingestion-service<br/>:8081"]
        C["categorization-service<br/>:8082"]
        Q["query-api<br/>:8080"]
        F["frontend<br/>:3001"]
    end

    I --> PG
    I --> KAFKA
    C --> KAFKA
    C --> PG
    Q --> PG
    F --> Q
    F --> I
    KUI --> KAFKA
```

Note that the frontend talks to **two** backends: `query-api` for reads and
`ingestion-service` for connecting a bank and triggering a sync. This is a
simplification — a real system would put an API gateway in front so the browser
sees one origin. For v1 each service the browser calls enables CORS for the frontend.
Today that is only `query-api`; `ingestion-service` needs it once the connect flow
exists. The gateway is noted as deferred work in [`08-decisions.md`](08-decisions.md).
