# Design

What the app must do, and how it works today. The [TrueLayer plan](truelayer-plan.md#target-architecture) shows
where it is heading.

## Requirements

The design exists to meet these. Each entry in [Decisions](decisions.md) names the ones
behind it.

| | The system must | Met by | Status |
| --- | --- | --- | --- |
| R1 | Collect transactions from a real bank without anyone pressing a button | [Connecting](truelayer-plan.md#2-connect-a-bank) and [polling](truelayer-plan.md#3-poll-for-transactions) | Not built |
| R2 | Show each payment once, even after it goes from pending to settled | [Duplicate checks](truelayer-plan.md#recognising-duplicates) and [pending matching](truelayer-plan.md#4-handle-pending-transactions) | Not built |
| R3 | Not lose a stored transaction when a service crashes | [`raw_transaction`](#write_model-what-the-bank-said) and the [outbox](#why-the-outbox) | Built |
| R4 | Put transactions into categories, and let the user correct them | [Rules and overrides](#choosing-a-category) | Built |
| R5 | Apply new rules to old transactions without asking the bank again, and keep the user's corrections | [Replay](#replay) | Built |
| R6 | Show settled spending by category and over time | [Analytics endpoints](#api) and [dashboard](#dashboard) | Built |
| R7 | Show how fresh the data is, and warn before bank access runs out | [Header and banner](#dashboard), then [late-sync warnings](truelayer-plan.md#5-tidy-up) | Partly built |
| R8 | Never see the user's bank password, and keep access tokens encrypted | [Connect flow](truelayer-plan.md#2-connect-a-bank) | Not built |
| R9 | Start with one command on a clean machine | [Docker Compose](../README.md#run-it) | Built |
| R10 | Teach event-driven design, using Kafka and separate services | [Events](#events) | Built |

R10 is a learning goal, not a user need. Without it, one service would be enough, with no
Kafka and no outbox.

### Limits

| | We have to work with |
| --- | --- |
| C1 | Reading bank data needs a licence, so we must go through a licensed provider |
| C2 | The provider does not tell us about new transactions |
| C3 | Bank access ends after 90 days, requests are rate-limited and history is limited |
| C4 | A payment's ID, amount and description can change when it settles |
| C5 | There is one user, with a few dozen transactions a day |

C2 to C4 still need checking against [TrueLayer's sandbox](truelayer-plan.md#1-try-the-sandbox).

### Out of scope

Payments, budgets, forecasting, multiple users, live updates and a mobile app.

## Overview

```mermaid
flowchart TB
    subgraph write["Collect"]
        direction LR
        SEED[Sample data] --> ING[ingestion-service]
        ING -->|"1. save"| W[("write_model")]
    end
    subgraph process["Categorise"]
        direction LR
        K[["Kafka"]] --> CAT[categorization-service]
        CAT -->|"3. save with category"| R[("read_model")]
    end
    subgraph show["Show"]
        direction LR
        API[query-api] --> FE[Dashboard]
    end
    write -->|"2. publish"| process
    process -->|"4. read"| show
```

| Service | Port | Job |
| --- | --- | --- |
| `ingestion-service` | 8081 | Stores transactions, publishes them to Kafka, runs replays |
| `categorization-service` | 8082 | Reads events, picks a category, writes the read model |
| `query-api` | 8080 | Serves the dashboard and saves manual category changes |

`common` holds the event classes that the first two share.

## From transaction to chart

1. On first start, `ingestion-service` creates one account and its sample transactions. It
   saves each transaction and an outbox row in the same database transaction.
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
| `bank_connection` | One row per connected bank: status, tokens and consent expiry |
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
- **`dedup_key`** identifies a transaction everywhere. It is unique per account in
  `raw_transaction` but across all accounts in the read model, so this needs another look
  before adding a second bank.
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

That ID is the sample account. Add `from` and `to` dates to replay only part of its history.

Replay reads `raw_transaction`, skips dropped rows and sends the rest through the outbox and
Kafka again. It never contacts the bank, and manual corrections are kept.

You can empty `categorized_transaction` first, but you don't have to. A full replay gives the
same rows back, apart from new values for `id` and `projected_at`.

## API

Dates look like `2026-12-30` and are in UTC. `from` is included and `to` is not.

| `query-api` endpoint | Returns |
| --- | --- |
| `GET /api/accounts` | Accounts with status, last sync and consent expiry |
| `GET /api/transactions` | Transactions, newest first |
| `GET /api/categories` | Categories used by the rules, plus `UNCATEGORIZED` |
| `GET /api/analytics/spend-by-category` | Total and count per category |
| `GET /api/analytics/spend-over-time` | Totals per `day`, `week` or `month`, including zeros |
| `PATCH /api/transactions/{dedupKey}/category` | Saves a correction, e.g. `{"category": "Bills"}`. 404 if the transaction does not exist. |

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
