# 01 — Overview

> This is the target design. For what exists today, see [Status](../README.md#status).

## What this is

A single-user personal finance aggregator. You connect your real bank account
through Open Banking, the system pulls your transactions on a schedule,
categorises them, and shows you where your money went — by category and over time.

## What Open Banking actually is

It is worth being precise about this, because the terminology makes it sound more
exotic than it is.

**Open Banking is regulated OAuth 2.0.** The consent flow below is the same
authorisation code flow as "Sign in with Google". PSD2 (EU) and the UK Open Banking
Standard did not invent a new protocol — they forced banks to expose an API and
wrapped four extra obligations around the standard flow:

| Added by regulation | What it means for us |
| --- | --- |
| **Legal mandate** | Banks *must* expose the API. It is not a favour. |
| **AISP licensing** | You need a licence to read someone's account data. TrueLayer holds one; we operate under theirs. This is why we cannot call banks directly. |
| **Strong Customer Authentication (SCA)** | The user must authenticate at their bank with two factors during the consent flow. |
| **90-day consent expiry** | Separate from, and shorter than, normal OAuth token lifetimes. Even with a valid refresh token, the user must re-approve after 90 days. |

That last row is the one that most affects the design — see
[`04-ingestion.md`](04-ingestion.md).

### The consent flow

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant FE as React frontend
    participant ING as ingestion-service
    participant TL as TrueLayer
    participant Bank as User's bank

    User->>FE: Click "Connect bank"
    FE->>ING: POST /connect/start
    ING-->>FE: TrueLayer authorisation URL
    FE->>User: Redirect to TrueLayer
    User->>TL: Choose bank
    TL->>Bank: Redirect to bank login
    User->>Bank: Authenticate with SCA
    Note over User,Bank: The password is entered on the bank's<br/>own page. It never reaches our app.
    Bank-->>TL: Consent granted
    TL-->>FE: Redirect to /callback with one-time code
    FE->>ING: POST /connect/callback with code
    ING->>TL: Exchange code for tokens (server-to-server)
    TL-->>ING: access_token + refresh_token
    ING->>ING: Encrypt and store tokens
    ING->>TL: GET /data/v1/accounts
    TL-->>ING: Account list
    ING-->>FE: Connection established
```

Two properties of this flow matter:

1. **We never see the user's bank credentials.** They are entered on the bank's own
   domain.
2. **The code-for-token exchange happens server-to-server.** The authorisation code
   is short-lived and single-use; the tokens it produces never touch the browser.

## Why TrueLayer

Every bank's Open Banking implementation differs — field names, pagination
behaviour, error semantics, quirks. TrueLayer normalises all of that behind one API
and, critically, holds the AISP licence that legally permits reading account data.

Provider was fixed to **TrueLayer only**. Plaid and Enable Banking were considered
and dropped; see [`08-decisions.md`](08-decisions.md).

## The constraint that shapes everything: no transaction webhooks

TrueLayer offers two kinds of webhook, and **neither one tells you a new
transaction has appeared**:

| Webhook | Fires when | Useful here? |
| --- | --- | --- |
| Payments API webhooks | A payment we initiated changes status | No — we do not initiate payments |
| Data API async webhook | A task *we* submitted finishes processing | No — it is a response to our own request, not a push about account activity |

There is no `new transaction posted` push notification available from TrueLayer.
(Plaid has an equivalent via `SYNC_UPDATES_AVAILABLE`; we are not using Plaid.)

**Therefore polling is the only option.** This is a provider constraint, not a
design shortcut — and that distinction is worth being able to defend. What *would*
be a design shortcut is polling naively. So the ingestion design has to earn its
keep:

- **Per-account variable cadence**, driven by a `next_poll_at` column, not one
  global interval.
- **Incremental fetches** using a per-account watermark, not full history every time.
- **Deliberate overlap plus deduplication**, because incremental fetching alone
  silently drops late-posting transactions.
- **Backoff with jitter** on failure, without losing the watermark.

All of that is specified in [`04-ingestion.md`](04-ingestion.md).

A consequence for the UI: the data is **not live**. The frontend must show a
"last synced" indicator so the user understands what they are looking at.

## Scope decisions

These are deliberate boundaries, not omissions.

### Single-tenant

**There is no user account system in this app.** There is no login, no `users`
table, no session management. The system serves exactly one person: the operator.

This is the right call for a portfolio project — building auth on top of the
OAuth flow would add a lot of surface area and demonstrate nothing that isn't
already demonstrated elsewhere. It is recorded as a decision so it reads as a
choice rather than a gap.

Consequence: `bank_connection` rows are not scoped to a user, and the API has no
authorisation layer. If this were ever multi-tenant, every query in
[`06-api-and-frontend.md`](06-api-and-frontend.md) would need a tenant predicate.

### Read-only

We use the Data API only. We never initiate payments. This keeps us clear of the
PISP side of PSD2 entirely.

## Non-goals for v1

- **No real-time streaming to the browser.** No WebSockets, no SSE. The dashboard
  fetches on load and on demand.
- **No ML categorisation.** A merchant lookup table, with a documented upgrade
  path. See [`05-events-and-consumers.md`](05-events-and-consumers.md).
- **No multi-user support.** See above.
- **No budgets, goals, or forecasting.** The scope is: ingest, categorise, show.
- **No mobile app.** Responsive web only.
- **No Kubernetes for v1.** Docker Compose is the dev and demo target. K8s
  manifests may be added later purely so the deployment story is real, but they
  are not on the critical path.

## What "done" looks like for v1

1. A real bank account connects through the TrueLayer sandbox and, ideally, live.
2. Transactions arrive automatically without anyone pressing a button.
3. Re-running ingestion never creates a duplicate.
4. A transaction that moves from pending to settled updates in place rather than
   appearing twice.
5. The transaction projection can be dropped and fully rebuilt by replaying
   `raw_transaction`.
6. The dashboard shows spend by category and spend over time, with an accurate
   last-synced timestamp.
7. `docker compose up` brings the whole thing up on a clean machine.

Point 5 is why the raw store keeps everything. See
[`02-architecture.md`](02-architecture.md).
