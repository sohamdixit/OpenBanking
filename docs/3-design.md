# 3. Design

How the system meets the [requirements](1-requirements.md), using the
[decisions](2-decisions.md) made from them.

## Overview

```mermaid
flowchart TB
    subgraph bank["Customer's other banks"]
        TL[TrueLayer]:::new
    end
    subgraph ingest["Collect (ingestion-service)"]
        direction LR
        CON["Connect bank,<br/>keep tokens"]:::new --> POLL["Poll twice a day<br/>and on app open"]:::new
        POLL --> REC["Skip duplicates,<br/>match pending"]:::new
        REC --> W[("write_model<br/>+ outbox")]
    end
    subgraph process["Categorise"]
        direction LR
        K[["Kafka"]] --> CAT[categorization-service] --> R[("read_model")]
    end
    LOGIN["Bank's login"]:::new
    subgraph show["Show"]
        direction LR
        API[query-api] --> FE[Dashboard]
    end
    bank -->|"accounts, transactions"| ingest
    ingest -->|"publish"| process
    process -->|"read"| show
    show -->|"connect bank, refresh"| ingest
    LOGIN --> show
    classDef new stroke:#2da44e,stroke-width:3px
    linkStyle 0,1,2,6,9,10 stroke:#2da44e,stroke-width:3px
```

Green parts are designed but not built. The demo uses sample data and a
stand-in login in their place, with one copy of each other part. The [build plan](4-build-plan.md) covers the green
parts in detail.

| Service | Port | Job |
| --- | --- | --- |
| `ingestion-service` | 8081 | Stores transactions, publishes them to Kafka, runs replays |
| `categorization-service` | 8082 | Reads events, picks a category, writes the read model |
| `query-api` | 8080 | Serves the dashboard and saves manual category changes |

`common` holds the event classes that the first two share.

## How it meets the requirements

This is the full design. The [requirements](1-requirements.md) show how much of it the demo has.

| Requirement | Met by |
| --- | --- |
| R1 Collect transactions | [Connecting a bank](4-build-plan.md#3-connect-a-bank), then [polling](4-build-plan.md#4-poll-for-transactions) twice a day |
| R2 Show each payment once | [`dedup_key`](4-build-plan.md#recognising-duplicates) and [pending matching](4-build-plan.md#5-handle-pending-transactions) |
| R3 Categories and corrections | [Merchant rules and overrides](#choosing-a-category) |
| R4 Apply new rules to old data | [Replay](#replay) from `raw_transaction` |
| R5 Spending totals | [Totals calculated on request](#api) |
| R6 Fresh data | Last sync time in the header, and a refresh when the app opens |
| R7 Disconnect and delete | Deleting the customer's rows from both schemas |
| R8 Available 99.9% | At least two copies of each service, and a Postgres standby |
| R9 Fast dashboard | Each query reads one customer's rows, through an index |
| R10 Shown within 10 seconds | The outbox is checked every second, and Kafka passes events straight on |
| R11 Nothing lost | The [outbox](#why-the-outbox), the Postgres standby and three Kafka servers |
| R12 Handle twice the peak | See [handling the expected traffic](#handling-the-expected-traffic) |
| R13 Customers see only their own data | [Login](#login), and a customer filter on every query |
| R14 Protect tokens | Encrypted, and only `ingestion-service` can read them |
| R15 Record staff access | A log entry each time staff open customer data |

## Handling the expected traffic

The load comes from the [expected scale](1-requirements.md#expected-scale), doubled as R12 asks.

| Part | Load it must handle | How it copes |
| --- | --- | --- |
| Polling | 74 requests a second to TrueLayer | Scheduled polls are spread over the day. Polls from customers opening the app cannot be, so more copies of `ingestion-service` share them. If TrueLayer says to slow down, we wait. |
| Outbox | 340 events a second | **Too slow today:** it sends 100 a second. Batches of 1,000 would reach about 500. |
| Kafka | 340 events a second | Events wait here if categorisation falls behind or stops, for up to 7 days. |
| Categorisation | 340 events a second | One copy handled about 2,600 a second. A second copy is there in case one fails. Three partitions allow up to three. |
| Postgres | 340 changes a second, 219 million rows | Each change touches a few rows, found through an index. A standby takes over if it fails. |
| Dashboard | 140 requests a second | One copy handled over 1,400 a second, with 95% answered within 25 ms. |

The measured figures come from a laptop running everything at once, with 1 million stored
transactions. That is far fewer than 219 million, so they show there is room to spare, not that
the full load will work. A load test must confirm that.

**When traffic jumps:**

- **Many customers join at once.** Importing 2,000 histories is 4.4 million events, or about
  4 hours at 340 a second. Imports go into the outbox a few accounts at a time, so new
  transactions do not wait behind them.
- **Rules change.** Replays run the same way, spread over up to 30 days.
- **Categorisation stops.** Customers see older data, but nothing is lost. An hour's backlog at
  the busiest rate clears in under 10 minutes, once the outbox and one copy are running again.

**What gives way first** as the bank grows is the outbox, then the single database. That is at
around 1 million customers.

## From transaction to chart

1. `ingestion-service` receives transactions. In the demo, it creates two customers and
   their sample transactions on first start. It saves each transaction and an outbox row in the same database transaction.
2. Every second, the outbox poller sends up to 100 unpublished rows to Kafka, oldest
   first, and marks them published.
3. `categorization-service` picks a category and saves the result to the read model.
4. The dashboard asks `query-api` for totals, which are calculated on request.

### Why the outbox

Saving to Postgres and sending to Kafka are two separate steps, and a crash between them
would lose the event. The outbox row is saved with the transaction, so the event is never
lost.

If the poller crashes after sending but before marking the row, the event is sent twice.
That is safe, because saving the same transaction again overwrites the same row.

The poller locks the rows it is working on, so two copies of the service never publish the
same rows at once.

## Data

One Postgres database with two schemas. Column types are in
[`init.sql`](../infra/postgres/init.sql).

```mermaid
flowchart TB
    subgraph W["write_model"]
        direction LR
        BC[bank_connection] --> A[account] --> RT[raw_transaction] --> O[outbox]
    end
    subgraph R["read_model"]
        direction LR
        MR[merchant_rule] --> CT[categorized_transaction]
        CO[category_override] --> CT
        AS[account_summary]
    end
    W -->|"events, through Kafka"| R
```

### `write_model`: what the bank said

| Table | Holds |
| --- | --- |
| `bank_connection` | One row per connected bank: the customer it belongs to, status, tokens and consent expiry |
| `account` | One row per bank account, plus its polling state |
| `raw_transaction` | Every transaction, including the bank's original response |
| `outbox` | Events waiting to be published, and those already sent |

`raw_transaction` is the permanent record. Its rows can be updated but are never deleted.
The token and polling columns are unused until TrueLayer is connected.

### `read_model`: what we worked out

| Table | Holds |
| --- | --- |
| `categorized_transaction` | What the dashboard shows. Can be rebuilt by a replay. |
| `merchant_rule` | Text to look for, and the category it means |
| `category_override` | Categories the user set by hand |
| `account_summary` | Account name, status and last sync, copied from `write_model` |

Overrides have their own table so that a replay does not erase them.

### Conventions

- **Money** is a whole number of pence in `amount_minor`, always stored with its
  `currency`. £12.34 is `1234`. Floating point would add rounding errors.
- **Sign:** negative is money out, positive is money in.
- **`customer_id`** is on every event and on the read model's transactions and accounts, so
  every query can be limited to one customer.
- **`dedup_key`** identifies a transaction within its account. Two accounts can have the same
  one.
- **Status** is `PENDING`, `SETTLED` or `DROPPED`. Dropped transactions stay in
  `raw_transaction` but do not appear in the read model.

## Events

All events go to one topic, `transactions`, as JSON. It has 3 partitions and keeps messages
for 7 days, which is Kafka's default.

Messages are keyed by account ID. Kafka only keeps order within a partition, so this makes
sure one account's events arrive in order.

| Event | Meaning | What the consumer does |
| --- | --- | --- |
| `TransactionIngested` | New or changed transaction | Saves the row |
| `TransactionSettled` | A pending transaction was replaced by a settled one | Saves the new row, deletes the old one |
| `TransactionDropped` | A pending transaction disappeared | Deletes the row |

Only `TransactionIngested` is sent today. The consumer already handles the other two.

The fields are defined in
[`TransactionEvent`](../common/src/main/java/com/openbanking/common/TransactionEvent.java)
and
[`TransactionPayload`](../common/src/main/java/com/openbanking/common/TransactionPayload.java).
Events never include the bank's original response, so TrueLayer's format stays inside
`ingestion-service`.

If an event keeps failing, the consumer retries it a few times, logs it and moves on. Once
the cause is fixed, a replay recovers it.

## Choosing a category

The first match wins:

1. The user's own correction (`MANUAL`)
2. A merchant rule (`RULE`)
3. The bank's category, if it sent one (`PROVIDER`)
4. `UNCATEGORIZED`

Rules are checked in `priority` order, lowest number first, against the merchant name and
the description. They can be `EXACT`, `CONTAINS` or `REGEX`, and all ignore case.

The source is saved as `category_source`. A growing share of `UNCATEGORIZED` means the
rules need work.

## Replay

Changing a rule does not change existing rows. To apply it to them, replay the account:

```bash
curl -X POST localhost:8081/admin/replay -H 'Content-Type: application/json' -d '{"accountId": "22222222-2222-2222-2222-222222222222"}'
```

That ID is Alex's account. Sam's is `44444444-4444-4444-4444-444444444444`. Add `from` and `to` dates to replay only part of its history.

Replay reads `raw_transaction`, skips dropped rows and sends the rest through the outbox and
Kafka again. It never contacts the bank, and manual corrections are kept.

You can empty `categorized_transaction` first, but you don't have to. A full replay gives the
same rows back, apart from new values for `id` and `projected_at`.

## Login

`query-api` needs a signed token (JWT) on every request, and takes the customer's ID from it.
The ID is never read from the URL or the request body, so changing them cannot reach another
customer's data.

In the demo, `POST /demo/login` with `{"customer": "alex"}` or `{"customer": "sam"}` returns a
token that lasts an hour. For a bank, replace `DemoLogin` and the demo's login page with the
bank's own login.

`/admin/replay` is on `ingestion-service`, which has no login yet. See
[what must be fixed](4-build-plan.md#what-must-be-fixed-first).

## API

Dates look like `2026-12-30` and are in UTC. `from` is included and `to` is not.

| `query-api` endpoint | Returns |
| --- | --- |
| `GET /api/accounts` | Accounts with status, last sync and consent expiry |
| `GET /api/transactions` | Transactions, newest first |
| `GET /api/categories` | Categories used by the rules, plus `UNCATEGORIZED` |
| `GET /api/analytics/spend-by-category` | Total and count per category |
| `GET /api/analytics/spend-over-time` | Totals per `day`, `week` or `month`, including zeros |
| `PATCH /api/transactions/{id}/category` | Saves a correction, e.g. `{"category": "Bills"}`. 404 if the customer has no such transaction. |

- **`/api/transactions`** accepts `from`, `to`, `category` (repeatable), `status`, `search`,
  `page` and `size`. It returns `items`, `page`, `size` and `hasMore`.
- **Both analytics endpoints** accept `from` and `to`, and default to the last 30 days
  including today. `spend-over-time` also accepts `granularity`, which defaults to `day`.
- **Spend** counts settled money out only. Pending amounts can still change.

`ingestion-service` has one endpoint, `POST /admin/replay`, described above. All three
services report their health at `/actuator/health`.

## Dashboard

There are three tabs: Dashboard, Transactions and Connect. Connect only shows the sample
account for now.

The header shows when the account was last synced and checks again every 30 seconds. A
banner appears when bank consent has 7 days or less left.
