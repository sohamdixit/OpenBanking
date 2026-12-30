# 4. TrueLayer plan

What is needed to replace the sample data with a real bank. None of this is built yet.

The details about TrueLayer below are assumptions until step 1 confirms them.

## Target architecture

Green boxes and arrows are new. The rest works today and does not need to change.

```mermaid
flowchart TB
    subgraph bank["Bank"]
        TL[TrueLayer]:::new
    end
    subgraph ingest["Collect (ingestion-service)"]
        direction LR
        CON["Connect bank,<br/>keep tokens"]:::new --> POLL["Poll on a<br/>schedule"]:::new
        POLL --> REC["Skip duplicates,<br/>match pending"]:::new
        REC --> W[("write_model<br/>+ outbox")]
    end
    subgraph process["Categorise"]
        direction LR
        K[["Kafka"]] --> CAT[categorization-service] --> R[("read_model")]
    end
    subgraph show["Show"]
        direction LR
        API[query-api] --> FE[Dashboard]
    end
    bank -->|"accounts, transactions"| ingest
    ingest -->|"publish"| process
    process -->|"read"| show
    show -->|"connect bank"| ingest
    classDef new stroke:#2da44e,stroke-width:3px
    linkStyle 0,1,2,6,9 stroke:#2da44e,stroke-width:3px
```

Everything new is in `ingestion-service`, apart from the connect page in the dashboard. The poller replaces the sample data.

## Steps

| Step | Done when | [Requirement](1-requirements.md#what-it-must-do) |
| --- | --- | --- |
| 1. Try the sandbox | The questions below are answered, with saved responses | Checks C2–C4 |
| 2. Connect a bank | The connect flow saves a connection, its accounts and encrypted tokens | R1, R8 |
| 3. Poll for transactions | New transactions arrive on their own, and polling twice adds no duplicates | R1, R2, C2, C3 |
| 4. Handle pending transactions | A payment that settles appears once, with the settled amount | R2, C4 |
| 5. Tidy up | Warnings and metrics are in place | R2, R4, R7 |

Each step includes its [tests](#tests).

## 1. Try the sandbox

Write a throwaway script that saves TrueLayer's raw responses. They will become test data.

- Does the sandbox return pending transactions, and do they settle?
- Are `provider_transaction_id` and `normalised_provider_transaction_id` filled in?
- Does `transaction_id` stay the same between calls?
- Is `amount` negative for money out, or is that in `transaction_type`?
- Are `merchant_name` and `transaction_category` filled in?
- How much history is returned?

If there are no pending transactions, step 4 will need hand-written test data. If the
provider IDs are missing, the [deduplication](#recognising-duplicates) order must change.

## 2. Connect a bank

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant FE as Frontend
    participant ING as ingestion-service
    participant TL as TrueLayer and bank

    User->>FE: Click "Connect bank"
    FE->>ING: POST /connect/start
    ING-->>FE: Login link
    FE->>TL: Send the user there
    User->>TL: Log in and approve
    TL-->>FE: Return to /callback with a code
    FE->>ING: POST /connect/callback
    ING->>TL: Swap the code for tokens
    TL-->>ING: Tokens
    ING->>TL: Ask for accounts
    TL-->>ING: Accounts
    ING-->>FE: Connected
```

The user logs in on the bank's own page, so we never see their password. Tokens stay in
`ingestion-service` and never reach the browser. The callback must check the `state` value
from the start of the flow, to block forged requests.

This also needs a `/callback` page in the frontend, and CORS on `ingestion-service`.

### Tokens and consent

These expire separately:

| | Lasts | When it runs out |
| --- | --- | --- |
| Access token | About 1 hour | Refresh it |
| User's consent | 90 days | The user must connect again |

- Check consent before the token. Refreshing a token does not renew consent.
- A refresh returns a new refresh token too. Save both together: losing the new one breaks
  the connection.
- Encrypt tokens with AES-GCM, and never log them.

A connection starts as `ACTIVE`. It becomes `EXPIRED` when consent runs out, `REVOKED` when
a refresh is rejected, or `ERROR` after 10 failures in a row. A later success clears
`ERROR`. The other two need a new connection, and the old one is kept for its history.

### New settings

```bash
TRUELAYER_CLIENT_ID=
TRUELAYER_CLIENT_SECRET=
TRUELAYER_ENVIRONMENT=sandbox
TRUELAYER_REDIRECT_URI=http://localhost:3000/callback
TOKEN_ENCRYPTION_KEY=          # openssl rand -base64 32
POLL_INTERVAL_ACTIVE=PT15M
POLL_INTERVAL_DORMANT=PT6H
POLL_OVERLAP_DAYS=3
```

## 3. Poll for transactions

TrueLayer does not notify us about new transactions, so we have to ask.

Once a minute, a scheduler picks the accounts whose `next_poll_at` has passed. It locks them
the same way the outbox poller does. For each account:

1. Stop if consent has expired.
2. Refresh the access token if needed.
3. Fetch settled transactions, starting 3 days before the newest one we have. The first poll
   fetches everything available.
4. Fetch all pending transactions.
5. In one database transaction, save the changes, their outbox rows and the next poll time.

Accounts with a transaction in the last 7 days are polled every 15 minutes, and others every
6 hours. A random ±10% stops them all polling at once.

The 3-day overlap catches transactions that show up late with an earlier date. Most of each
response will already be known, so only send an event when something changed.

### Recognising duplicates

`dedup_key` uses the first of these that is available:

1. `ptx:` + `provider_transaction_id`
2. `nrm:` + `normalised_provider_transaction_id`
3. `syn:` + a hash of account, date, amount, currency and cleaned-up description

TrueLayer's own `transaction_id` may change when a payment settles, so it is stored but not
used. With option 3, two identical payments on the same day count as one.

### When a poll fails

Wait 15 minutes, doubling each time up to 6 hours. Keep the old starting point, so nothing is
missed.

| Response | Action |
| --- | --- |
| 401 | Refresh the token and retry once, then mark `REVOKED` |
| 403 | Mark `EXPIRED` and stop polling |
| 429 | Wait as long as `Retry-After` says. Do not count it as a failure. |
| 5xx or timeout | Wait and try again |

## 4. Handle pending transactions

A card payment is pending first and settles later. In between, its amount, description and ID
can all change. If we treat the two as unrelated, the payment appears twice.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING
    [*] --> SETTLED: already settled
    PENDING --> SETTLED: same key
    PENDING --> DROPPED: matched, or gone 7 days
```

When a pending transaction is missing from the latest response, look for a settled one that:

- is on the same account
- is within 5 days of it
- differs by no more than 25% or £5, whichever is larger
- has a similar description
- is not already matched

If there is a match, mark the pending row `DROPPED`, point its `settled_by` at the settled
row and send `TransactionSettled`. If there is still no match after 7 days, mark it `DROPPED`
and send `TransactionDropped`.

This will sometimes match the wrong payments. The limits are guesses, so log each match and
adjust them using real data. Nothing is lost, because `raw_transaction` keeps both rows.

## 5. Tidy up

- Show in the header when syncing is late, or when the connection is broken.
- Count duplicates skipped, pending matches, failed polls and uncategorised transactions.

## Tests

Use JUnit, Testcontainers for Postgres and Kafka, and WireMock to stand in for TrueLayer.
Pass in a `Clock` so tests can control the time.

These two cover code that already exists, so they can be written now:

1. Events are still delivered after Kafka goes down and comes back.
2. A replay rebuilds the same rows and keeps manual corrections.

These come with the steps above:

3. A token refresh saves the new refresh token.
4. Polling twice creates one row.
5. A failed poll does not move the starting point.
6. Polling stops when consent expires.
7. A pending payment that settles becomes one row, with the settled amount.

## Optional

No requirement needs these, so they come last, if at all.

- **A "Sync now" button.** It would only set `next_poll_at` to now, so there is still just one
  way to poll. Limit it to once a minute per account.
- **Deleting old outbox rows.** With a few dozen transactions a day, the table stays small.
- **JSON logs with the account ID.** Useful only if plain logs become hard to follow.
