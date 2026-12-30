# 4. Build plan

What it would take to get from the demo to something a bank could run. None of this is built
yet.

The details about TrueLayer are assumptions until step 1 confirms them.

## What must be fixed first

The design holds up, but the demo has gaps that no bank could go live with.

| Problem in the demo | Why it matters | Smallest fix | Step |
| --- | --- | --- | --- |
| No login, and `/admin/replay` is open to anyone | Anyone can read or change every transaction | The bank's login, with staff-only access to `/admin` | 2 |
| Data does not record which customer it belongs to | Customers would see each other's spending | Add `customer_id`, and filter every query by it | 2 |
| `dedup_key` is shared across all accounts in the read model | One customer's payment could overwrite another's | Make it unique per account, as in `raw_transaction` | 2 |
| No automated tests | Nobody can safely change software that handles bank data | The [tests](#tests) below | All |
| Events that keep failing are only logged | A transaction can go missing without anyone noticing | Move them to a separate Kafka topic, and raise an alert | 6 |
| The outbox sends at most 100 events a second, and two copies could send them out of order | It needs to handle 340 a second, with a spare copy running | Bigger batches, with one copy sending at a time | 6 |
| Customer data is never deleted | It breaks data protection law | Delete it when a customer leaves, or after 2 years | 6 |
| One copy of everything, with a default database password | One failure stops the service, and the password is public | Two copies, a database standby, and a login per service from the secret store | 6 |

## Steps

| Step | Done when | [Requirement](1-requirements.md) |
| --- | --- | --- |
| 1. Try the sandbox | The questions below are answered, with saved responses | Checks C2 and C5 |
| 2. Support many customers | Customers log in and can only reach their own data | R13 |
| 3. Connect a bank | The connect flow saves a connection, its accounts and encrypted tokens | R1, R14, C4 |
| 4. Poll for transactions | New transactions arrive on their own, and polling twice adds no duplicates | R1, R2, R6 |
| 5. Handle pending transactions | A payment that settles appears once, with the settled amount | R2 |
| 6. Get ready to go live | A load test passes at 340 events a second, and a failed server loses nothing | R4, R7–R12, R15, C6 |

## 1. Try the sandbox

Write a throwaway script that saves TrueLayer's raw responses. They will become test data.

- Does the sandbox return pending transactions, and do they settle?
- Are `provider_transaction_id` and `normalised_provider_transaction_id` filled in?
- Does `transaction_id` stay the same between calls?
- Is `amount` negative for money out, or is that in `transaction_type`?
- Are `merchant_name` and `transaction_category` filled in?
- How much history is returned?

If there are no pending transactions, step 5 will need hand-written test data. If the
provider IDs are missing, the [deduplication](#recognising-duplicates) order must change.

## 2. Support many customers

- Log customers in through the bank, and take the customer's ID from their login, never from
  the request.
- Add `customer_id` to accounts, events and the read model, with an index on customer and date.
- Return "not found" for anything that belongs to someone else.
- Replace `init.sql` with Flyway, so tables can change without losing data.

## 3. Connect a bank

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
| Customer's consent | 90 days | The customer confirms in our app that they still want to share |

- Check consent before the token. Refreshing a token does not renew consent.
- Ask customers to confirm 7 days before the 90 days run out.
- A refresh returns a new refresh token too. Save both together: losing the new one breaks
  the connection.
- Encrypt tokens with AES-GCM, using a key from the bank's secret store, and never log them.

A connection starts as `ACTIVE`. It becomes `EXPIRED` when consent runs out, and works again
once the customer confirms. It becomes `ERROR` after 4 failures in a row, about 2 days, until a
poll succeeds. If the bank rejects a refresh it becomes `REVOKED`, and the customer must connect
again.

### New settings

```bash
TRUELAYER_CLIENT_ID=
TRUELAYER_CLIENT_SECRET=
TRUELAYER_ENVIRONMENT=sandbox
TRUELAYER_REDIRECT_URI=http://localhost:3000/callback
TOKEN_ENCRYPTION_KEY=          # from the secret store in production
POLL_INTERVAL=PT12H
POLL_OVERLAP_DAYS=3
```

## 4. Poll for transactions

TrueLayer does not notify us about new transactions, so we have to ask.

A scheduler picks the accounts whose `next_poll_at` has passed. Several copies can share the
work, using the same row locks as the outbox poller. For each account:

1. Stop if consent has expired.
2. Refresh the access token if needed.
3. Fetch settled transactions, starting 3 days before the newest one we have. The first poll
   fetches everything available.
4. Fetch all pending transactions.
5. In one database transaction, save the changes, their outbox rows and the next poll time.

Each account is polled twice a day, spread evenly to avoid bursts. The legal limit is 4 times
in 24 hours while the customer is away, so count failed polls too.

Opening the app sets `next_poll_at` to now, at most once an hour. TrueLayer must be told the
customer is present, by sending
[their IP address](https://docs.truelayer.com/docs/http-headers), so that the refresh does not
count towards the limit.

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

Wait until the next scheduled poll, and keep the old starting point so nothing is missed.

| Response | Action |
| --- | --- |
| 401 | Refresh the token and retry once, then mark `REVOKED` |
| 403 | The bank has ended access, so mark `REVOKED` and stop polling |
| 429 | Wait as long as `Retry-After` says. Do not count it as an error. |
| 5xx or timeout | Try again at the next poll |

## 5. Handle pending transactions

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

## 6. Get ready to go live

- Fix the remaining problems in [the table above](#what-must-be-fixed-first).
- Replay every account, a few at a time, when the rules change.
- Raise alerts for failed polls, growing queues, slow requests and wrong pending matches.
- Record staff access to customer data.
- Run a load test, a restore from backup and a security test, then start with a few customers.

## Tests

Use JUnit, Testcontainers for Postgres and Kafka, and WireMock to stand in for TrueLayer.
Pass in a `Clock` so tests can control the time.

These two cover code that already exists, so they can be written now:

1. Events are still delivered after Kafka goes down and comes back.
2. A replay rebuilds the same rows and keeps manual corrections.

These come with the steps above:

3. A customer cannot read or change another customer's data.
4. A token refresh saves the new refresh token.
5. Polling twice creates one row.
6. A failed poll does not move the starting point.
7. Polling stops when consent expires.
8. A pending payment that settles becomes one row, with the settled amount.
