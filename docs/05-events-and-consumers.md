# 05 — Events and consumers

> This is the target design. For what exists today, see [Status](../README.md#status).

## The topic

| Property | Value | Why |
| --- | --- | --- |
| Name | `transactions` | |
| Partitions | 3 | Enough to demonstrate partitioning; more than needed |
| Replication factor | 1 | Single broker in Compose. Would be 3 in production. |
| Key | `account_id` | See below |
| Value format | JSON (Jackson) | See below |
| Retention | 7 days (Kafka default) | Kafka is transport, not the archive |

### Why the key is `account_id`

Kafka guarantees ordering **within a partition**, not across a topic. Keying by
`account_id` puts every event for one account on one partition, so they are
consumed in the order they were produced.

That matters because of pending-to-settled. A `TransactionIngested` for a pending
row and the `TransactionSettled` that supersedes it must arrive in order. Keyed by
transaction, they could land on different partitions, be consumed by different
threads, and apply out of order — leaving a settled transaction overwritten by a
stale pending one.

Ordering per account, concurrency across accounts. That is the right granularity
here.

### Why JSON and not Avro

Avro with a Schema Registry is what a production system would use: compact, and
schema compatibility is enforced at publish time rather than discovered at 3am.

It is not used here because the registry is another container, another dependency,
and a build-time codegen step — cost paid for a benefit that only materialises with
multiple teams and multiple consumers. With one producer and one consumer in one
repo, a shared Java record in the `common` module gives compile-time safety already.

This is a deliberate trade, recorded in [`08-decisions.md`](08-decisions.md), and
the migration path is real: the events carry a `schemaVersion` field from day one.

### Where the archive really is

Kafka is **not** the source of truth. `write_model.raw_transaction` is. Kafka is
the transport between two services.

This is worth stating because "we can replay from Kafka" is a common claim that
quietly depends on infinite retention — which nobody actually runs. Replay here
reads from Postgres and re-publishes. Retention can be anything.

---

## Event schema

Defined once in the `common` module and shared by producer and consumer.

```java
public record TransactionEvent(
    String eventId,          // UUID, unique per emission
    String eventType,        // TransactionIngested | TransactionSettled | TransactionDropped
    int schemaVersion,       // 1
    Instant occurredAt,      // when we emitted it
    String accountId,        // partition key
    String dedupKey,         // the idempotency key downstream
    TransactionPayload payload
) {}

public record TransactionPayload(
    long amountMinor,        // signed, minor units
    String currency,         // ISO 4217
    Instant bookedAt,
    String description,
    String merchantName,     // nullable
    String providerCategory, // nullable, TrueLayer's own guess
    String status,           // PENDING | SETTLED | DROPPED
    String supersedesDedupKey // nullable, set on TransactionSettled
) {}
```

### What is deliberately absent

**The raw TrueLayer payload.** Publishing the provider response would couple every
downstream consumer to TrueLayer's schema — precisely the coupling TrueLayer was
adopted to avoid. `ingestion-service` maps provider shape to our shape at the
boundary, and that mapping is the only place in the system that knows TrueLayer
exists.

If the provider is ever swapped, one mapper changes and nothing downstream notices.

**Tokens, account numbers, sort codes.** Nothing that identifies the account beyond
our internal UUID goes on the topic.

### The three event types

| Event | Emitted when | Consumer action |
| --- | --- | --- |
| `TransactionIngested` | A new transaction is seen, or a known one's amount/status changed | Upsert the projection row |
| `TransactionSettled` | A pending transaction was matched to a settled one | Upsert settled row, delete the superseded pending row |
| `TransactionDropped` | A pending transaction vanished without settling | Delete the projection row |

`TransactionSettled` carries `supersedesDedupKey` so the consumer can perform both
halves of the swap atomically, without needing to reconstruct the link itself.

---

## The outbox poller

Runs inside `ingestion-service` on a 1-second schedule.

```mermaid
sequenceDiagram
    autonumber
    participant OP as "Outbox poller, 1s"
    participant DB as Postgres
    participant K as Kafka

    OP->>DB: BEGIN
    OP->>DB: SELECT * FROM outbox<br/>WHERE published_at IS NULL<br/>ORDER BY id LIMIT 100<br/>FOR UPDATE SKIP LOCKED
    DB-->>OP: Rows in id order

    loop for each row
        OP->>K: send(key = aggregate_id, value = payload)
        K-->>OP: Ack
        OP->>DB: UPDATE outbox SET published_at = now()
    end

    OP->>DB: COMMIT

    Note over OP,K: Crash after send, before COMMIT?<br/>Rows stay unpublished and<br/>republish next tick.<br/>At-least-once. Consumers absorb it.
```

`ORDER BY id` preserves emission order. `SKIP LOCKED` keeps multiple instances from
publishing the same row. `LIMIT 100` bounds how much a single tick can hold locks
for.

Planned: a nightly job deletes published rows after 7 days — retained briefly so that
"was this event actually published?" is answerable during debugging.

---

## `categorization-service`

A Kafka consumer whose entire job is to turn events into projection rows.

```mermaid
sequenceDiagram
    autonumber
    participant K as Kafka
    participant C as categorization-service
    participant RM as read_model

    K->>C: TransactionEvent (batch)

    loop for each event
        alt eventType = TransactionDropped
            C->>RM: DELETE FROM categorized_transaction<br/>WHERE dedup_key = ?
        else Ingested or Settled
            C->>RM: SELECT category FROM category_override<br/>WHERE dedup_key = ?
            alt Override exists
                C->>C: category = override, source = MANUAL
                Note over C: User's correction always wins,<br/>including across replays.
            else No override
                C->>RM: SELECT * FROM merchant_rule ORDER BY priority
                C->>C: Match against merchant_name, then description
                alt Rule matched
                    C->>C: source = RULE
                else No rule matched
                    alt providerCategory present
                        C->>C: category = providerCategory, source = PROVIDER
                    else
                        C->>C: category = UNCATEGORIZED, source = UNCATEGORIZED
                    end
                end
            end

            C->>RM: BEGIN
            C->>RM: UPSERT categorized_transaction<br/>ON CONFLICT (dedup_key) DO UPDATE
            opt eventType = TransactionSettled
                C->>RM: DELETE WHERE dedup_key = supersedesDedupKey
            end
            C->>RM: COMMIT
        end
    end

    C->>K: Commit offsets (after the batch)
```

### Idempotency

Every write is an upsert keyed on `dedup_key`, so redelivery converges on the same
row. This is what makes at-least-once delivery from the outbox acceptable, and what
makes replay safe.

Offsets are committed **after** the database write, not before. A crash in between
means redelivery — which is harmless — whereas the reverse ordering would silently
drop an event.

An event that keeps failing is retried a few times, then logged and skipped so it does
not block the partition. Once the cause is fixed, a replay recovers it.

### The categorisation cascade

```mermaid
flowchart TB
    A[Transaction event] --> B{Manual override<br/>for this dedup_key?}
    B -->|Yes| C["category = override<br/>source = MANUAL"]
    B -->|No| D{Merchant rule matches?}
    D -->|Yes| E["category = rule.category<br/>source = RULE"]
    D -->|No| F{TrueLayer supplied<br/>a category?}
    F -->|Yes| G["category = providerCategory<br/>source = PROVIDER"]
    F -->|No| H["category = UNCATEGORIZED<br/>source = UNCATEGORIZED"]

    style C fill:#22543d,color:#fff
    style H fill:#744210,color:#fff
```

Order is deliberate: the user's explicit correction beats our rules, our rules beat
the provider's guess, and an honest `UNCATEGORIZED` beats a fabricated category.

The proportion of transactions landing on `UNCATEGORIZED` is the metric that tells
you whether the rule table is good enough. It is queryable directly, because
`category_source` is stored.

### Why a lookup table and not ML

For v1, rules are rows in `merchant_rule`:

| pattern | match_type | category | priority |
| --- | --- | --- | --- |
| `TESCO` | `CONTAINS` | `Groceries` | 100 |
| `SAINSBURY` | `CONTAINS` | `Groceries` | 100 |
| `TFL` | `CONTAINS` | `Transport` | 100 |
| `AMZN` | `CONTAINS` | `Shopping` | 200 |

It is unglamorous and it works. It is also **explainable** — you can always say
exactly why a transaction got a category — and the manual override loop below turns
every correction into a permanent improvement.

An ML classifier needs labelled training data that does not exist yet. The override
table *is* that dataset being built, so the upgrade path is real rather than
aspirational:

1. Lookup table (v1)
2. Rules engine — amount ranges, day of week, account
3. Classifier trained on accumulated overrides

Recorded in [`08-decisions.md`](08-decisions.md).

### Manual re-categorisation

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant FE as React
    participant API as query-api
    participant RM as read_model

    U->>FE: Change "AMZN MKTP" from Shopping to Groceries
    FE->>API: PATCH /api/transactions/{dedupKey}/category
    API->>RM: UPSERT category_override
    API->>RM: UPDATE categorized_transaction<br/>SET category = ?, source = MANUAL
    API-->>FE: 200
    FE->>FE: Update in place, no refetch

    Note over RM: The override row is what matters.<br/>The projection update is just so<br/>the UI is correct immediately.
```

The override lives in its own table specifically so that a replay re-applies it.
Were it only a column on the projection, rebuilding would erase every correction the
user ever made — a silent, infuriating data loss bug.

---

## Replay

Rebuilds the projection from `raw_transaction`, which keeps the full history. The
events travel through the outbox and Kafka like any others, so replay uses the same
path as normal ingestion.

```mermaid
sequenceDiagram
    autonumber
    actor Dev
    participant ING as ingestion-service
    participant WM as write_model
    participant K as Kafka
    participant CAT as categorization-service
    participant RM as read_model

    Note over Dev: Categorisation rules changed.<br/>Existing rows have stale categories.

    Dev->>RM: TRUNCATE categorized_transaction
    Note over RM: merchant_rule and category_override<br/>are NOT truncated.

    Dev->>ING: POST /admin/replay<br/>{accountId, from?, to?}
    ING->>WM: SELECT * FROM raw_transaction<br/>WHERE account_id = ?<br/>AND status is not DROPPED<br/>AND booked_at in [from, to)<br/>ORDER BY first_seen_at
    WM-->>ING: Historical rows

    ING->>WM: INSERT outbox row per transaction<br/>(same dedup_key, original order)
    WM->>K: Outbox poller publishes

    K->>CAT: Deliver
    CAT->>RM: Re-apply overrides, re-match rules, upsert

    Note over RM: Projection rebuilt.<br/>Zero calls to TrueLayer.<br/>Manual corrections intact.
```

Three properties make this safe:

1. **No external calls.** Everything replayed comes from our own database, so rate
   limits, history caps and consent expiry are all irrelevant.
2. **Idempotent consumers.** Replaying without truncating first produces the same
   result — it is not required to clear the table, just faster.
3. **Overrides survive**, because they live outside the projection.

Planned: an integration test for truncate-and-replay. It should assert the rebuilt
projection matches the original in everything except `id` and `projected_at`, which are
regenerated on insert.
