# 04 — Ingestion

> This is the target design. For what exists today, see [Status](../README.md#status).

This is the hard part of the project. Kafka and CQRS are structure; this is where
the actual problems are.

Five things have to be right:

1. Polling on a per-account cadence without a naive loop
2. Fetching incrementally without silently missing late-posting transactions
3. Recognising a transaction we have already seen
4. Handling pending transactions becoming settled ones
5. Keeping tokens alive and noticing when consent dies

---

## 1. The scheduler

There is no `while(true)`, and no external cron. A single Spring `@Scheduled`
method runs every 60 seconds and asks the database which accounts are due:

```sql
SELECT * FROM write_model.account
WHERE next_poll_at <= now()
ORDER BY next_poll_at
LIMIT 10
FOR UPDATE SKIP LOCKED;
```

`FOR UPDATE SKIP LOCKED` is doing real work here: if two instances of
`ingestion-service` run, each claims a different set of rows rather than both
polling the same account. It is a row-level work queue in Postgres, and it costs
one clause.

Cadence is per-account state, not a global constant:

| Tier | Condition | Interval |
| --- | --- | --- |
| `ACTIVE` | A transaction in the last 7 days | 15 minutes |
| `DORMANT` | No transaction in 7+ days | 6 hours |

After each poll, the tier is re-evaluated and `next_poll_at` is set to
`now() + interval + jitter`. Jitter (±10%) stops every account from stacking up on
the same tick after a restart.

```mermaid
sequenceDiagram
    autonumber
    participant T as "@Scheduled (60s)"
    participant DB as Postgres
    participant P as PollService
    participant TL as TrueLayer

    T->>DB: Claim due accounts (SKIP LOCKED)
    DB-->>T: [account 123, account 456]

    loop for each claimed account
        T->>P: poll(account)
        P->>P: Check consent_expires_at
        alt Consent expired
            P->>DB: connection.status = EXPIRED
            P->>DB: next_poll_at = now() + 24h
            Note over P,DB: Stop hammering an account<br/>that cannot be read.
        else Consent valid
            P->>P: Ensure fresh access token
            P->>TL: GET settled transactions (from = watermark - 3d)
            P->>TL: GET pending transactions (full snapshot)
            alt Success
                P->>DB: Reconcile + persist (one transaction)
                P->>DB: consecutive_failures = 0
                P->>DB: next_poll_at = now() + tier interval + jitter
            else Failure
                P->>DB: consecutive_failures += 1
                P->>DB: next_poll_at = now() + backoff
                Note over P,DB: Watermark NOT advanced.<br/>Nothing is lost.
            end
        end
    end
```

The critical property: **the watermark only advances on success.** A failed poll
changes nothing except when we will try again.

---

## 2. Incremental fetch, with deliberate overlap

The naive version is `from = settled_watermark`. It loses data.

Transactions do not always appear in the order they occurred. A card payment made
on Friday can post on Monday with Friday's timestamp — now *behind* a watermark
that moved forward over the weekend. Query strictly from the watermark and that
transaction is never seen.

So the window deliberately overlaps:

```
from = settled_watermark - 3 days
to   = now()
```

This re-fetches transactions we already have on every poll. That is intentional,
and it is only safe because deduplication is reliable — which is why the dedup key
in [`03-data-model.md`](03-data-model.md) gets so much attention. **The overlap and
the dedup key are one design, not two.**

Three days is a starting value, chosen to cover a weekend plus a bank holiday. It
is a tunable, and the right way to tune it is to log how far behind the watermark
newly-discovered transactions arrive, then set the window from observed data.

First-ever poll for an account fetches the full available history instead
(TrueLayer's retention depends on the bank; typically up to 24 months).

---

## 3. Reconciliation

Pending and settled transactions come from different endpoints and behave
differently, so they are reconciled differently:

- **Settled** — incremental, append-mostly. Upsert by dedup key.
- **Pending** — a **full snapshot**, replaced wholesale each poll. The pending set
  is small and volatile; a transaction can vanish from it without ever settling
  (an authorisation that expires).

```mermaid
flowchart TB
    Start[Poll response received] --> S[Settled list]
    Start --> P[Pending list]

    S --> S1[Resolve dedup key for each]
    S1 --> S2["UPSERT raw_transaction<br/>ON CONFLICT dedup_key DO UPDATE"]
    S2 --> S3{Row is new,<br/>or amount/status changed?}
    S3 -->|Yes| S4[INSERT outbox row]
    S3 -->|No| S5["Touch last_seen_at only.<br/>No event."]

    P --> P1[Resolve dedup key for each]
    P1 --> P2[UPSERT as status = PENDING]
    P2 --> P3[Compare against stored PENDING set]
    P3 --> P4{Stored pending row<br/>missing from snapshot?}
    P4 -->|Yes| P5[Attempt settle-match]
    P4 -->|No| P6[Still pending, no change]

    S4 --> W[Advance watermark]
    P5 --> W
    P6 --> W
    S5 --> W

    style S5 fill:#2d3748,color:#fff
```

The branch at `S3` matters more than it looks. Because of the 3-day overlap, most
transactions in every response are already known. Emitting an event for each one
would flood the topic with no-ops. **Events are only emitted when something
actually changed.**

All of this — the upserts, the outbox inserts, the watermark update — happens in
**one database transaction**. If any part fails, the poll is a no-op and is retried
later.

---

## 4. Pending to settled

This is the most fintech-specific problem in the system, and the one most worth
being able to explain.

A card payment appears first as **pending**, then settles. Between those states:

- The **amount can change.** Restaurant tips, foreign exchange rates applied at
  settlement, fuel pumps that pre-authorise £99 and settle at £43.
- The **identifier can change.** The pending row can disappear entirely and the
  settled transaction arrive as a new object with a different ID.
- The **description can change**, often becoming cleaner.

Treat them as unrelated and every card payment appears twice.

```mermaid
stateDiagram-v2
    [*] --> PENDING: First seen in pending snapshot
    [*] --> SETTLED: Seen directly as settled<br/>(fast-settling payment)

    PENDING --> PENDING: Still in snapshot,<br/>amount may change
    PENDING --> SETTLED: Same dedup key<br/>appears as settled
    PENDING --> DROPPED: Vanished from snapshot,<br/>matched to a settled row
    PENDING --> DROPPED: Vanished from snapshot,<br/>no match, 7 days elapsed

    SETTLED --> SETTLED: Re-seen in overlap window.<br/>No event emitted.

    DROPPED --> [*]
    SETTLED --> [*]

    note right of DROPPED
        Row is kept, never deleted.
        settled_by points at the
        transaction that replaced it.
    end note
```

### The matching heuristic

When a pending row disappears from the snapshot, look for a settled transaction
that could be the same payment:

| Criterion | Tolerance |
| --- | --- |
| Same account | Exact |
| `booked_at` | Within 5 days of the pending timestamp |
| Amount | Within 25% **or** £5, whichever is larger |
| Description | Normalised similarity above a threshold |
| Not already matched | Each settled row matches at most one pending row |

On a match: the pending row becomes `DROPPED`, `settled_by` points at the settled
row, and a `TransactionSettled` event is emitted so the projection replaces the
pending entry rather than accumulating both.

Unmatched after 7 days: `DROPPED` with `settled_by` null — a genuine expired
authorisation. A `TransactionDropped` event removes it from the read model.

**This heuristic is wrong sometimes.** Two similar payments to the same merchant on
the same day can be matched to the wrong settled row. The amount tolerance is a
guess that needs tuning against real data. This is stated plainly rather than
hidden because a heuristic you can describe the failure modes of is a strength; one
you present as exact is a liability.

The mitigation is that `raw_transaction` keeps everything. A bad match is a wrong
projection, not lost data, and a corrected rule plus a replay fixes it.

---

## 5. Tokens and consent

Two independent clocks. Confusing them is the classic Open Banking bug.

```mermaid
sequenceDiagram
    autonumber
    participant P as PollService
    participant DB as Postgres
    participant TL as TrueLayer

    P->>DB: Load connection
    P->>P: consent_expires_at in the past?

    alt Consent expired (the 90-day clock)
        P->>DB: status = EXPIRED
        Note over P,DB: No refresh can fix this.<br/>Only the user re-consenting.
        P-->>P: Abort poll
    else Consent valid
        P->>P: access_token_expires_at within 60s?
        alt Token still fresh
            P->>TL: Call API with current token
        else Token stale (the ~1-hour clock)
            P->>TL: POST /connect/token (grant_type=refresh_token)
            alt Refresh succeeded
                TL-->>P: New access_token AND new refresh_token
                P->>DB: Persist BOTH, atomically
                Note over P,DB: Refresh tokens rotate.<br/>Losing the new one<br/>breaks the connection<br/>permanently.
                P->>TL: Call API with new token
            else Refresh rejected
                P->>DB: status = REVOKED
                Note over P,DB: User revoked access<br/>at their bank.
                P-->>P: Abort poll
            end
        end
    end
```

### Why the 90-day clock is different

A refresh token can be perfectly valid while consent has expired. The refresh may
even succeed, and then every data call returns 403. Code that only watches token
expiry will retry forever against an account it can never read.

So `consent_expires_at` is checked **before** the token, and it is stored at grant
time as `now() + 90 days` rather than inferred from any error.

The UI needs to warn ahead of the deadline — see
[`06-api-and-frontend.md`](06-api-and-frontend.md). Silent expiry is a bad
experience: the data just stops, with no indication why.

### Connection states

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: OAuth callback completes
    ACTIVE --> ACTIVE: Token refreshed successfully
    ACTIVE --> EXPIRED: consent_expires_at passed
    ACTIVE --> REVOKED: Refresh rejected by TrueLayer
    ACTIVE --> ERROR: Repeated unexplained failures
    ERROR --> ACTIVE: A later poll succeeds
    EXPIRED --> [*]: User reconnects (new connection row)
    REVOKED --> [*]: User reconnects (new connection row)
```

`EXPIRED` and `REVOKED` are terminal. Recovery is a fresh consent flow, which
creates a new `bank_connection` row. The old row is kept — its transactions are
still valid history.

### Token storage

Encrypted at rest with AES-GCM, key supplied via environment variable, never
committed. Tokens are never logged, never returned by any API endpoint, and never
sent to the browser. `ingestion-service` is the only service with the key.

This is adequate for a single-user project and is **not** what a regulated
institution would do — that would be a KMS or HSM with key rotation and audit
logging. Recorded as a deliberate scope limit in [`08-decisions.md`](08-decisions.md).

---

## 6. Rate limits and backoff

TrueLayer rate-limits per client. Exceeding it degrades every account, not just the
one being polled, so a failure backs off the whole account, not a single request.

```
delay = min(15 min * 2^(consecutive_failures - 1), 6 hours) ± 10% jitter
```

| Failures | Next attempt |
| --- | --- |
| 1 | ~15 min |
| 2 | ~30 min |
| 3 | ~1 hour |
| 4 | ~2 hours |
| 5 | ~4 hours |
| 6+ | ~6 hours (capped) |

Handling by response:

| Response | Action |
| --- | --- |
| `429` | Honour `Retry-After` if present, else backoff. Do not count as a hard failure. |
| `401` | Refresh once, retry once. Still failing → `REVOKED`. |
| `403` | Likely consent expired → mark `EXPIRED`, stop polling. |
| `5xx` | Backoff. Provider problem, not ours. |
| Timeout | Backoff. Watermark untouched. |

After 10 consecutive failures the connection goes to `ERROR` and surfaces in the
UI. Failing quietly forever is worse than failing visibly.

---

## 7. Manual sync

Planned alongside the scheduler: a "sync now" button in the UI, because waiting 15
minutes to see whether the thing works is intolerable during development and
unsatisfying in use.

It sets `next_poll_at = now()` and returns immediately — it does **not** call
TrueLayer inline. The scheduler picks it up within 60 seconds.

This keeps a single code path for polling. A manual sync that called TrueLayer
directly would be a second implementation of the poll cycle that could drift from
the scheduled one, and would let a user bypass the rate limiter by clicking
repeatedly.

Rate-limited to once per minute per account regardless.
