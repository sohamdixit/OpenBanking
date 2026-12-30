# 06 — API and frontend

> This is the target design. For what exists today, see [Status](../README.md#status).

## Two backends, one browser

The frontend talks to two services:

| Service | Port | Purpose |
| --- | --- | --- |
| `query-api` | 8080 | All reads, plus manual re-categorisation |
| `ingestion-service` | 8081 | Connecting a bank and triggering a sync (planned) |

A real system would put an API gateway in front so the browser sees one origin. For
v1 each service the browser calls enables CORS for the frontend, which holds a base URL
for each. Today the frontend only calls `query-api`. This is a known simplification, recorded in
[`08-decisions.md`](08-decisions.md).

It is done this way rather than proxying connect calls through `query-api` because
that would put write-side concerns into a service whose entire justification is
being a thin read layer.

---

## `query-api` endpoints

All use `read_model` only and never query `write_model`. Every `from` / `to` is an ISO
date (`2026-09-06`) in UTC: `from` is inclusive, `to` is exclusive.

### `GET /api/accounts`

Connected accounts with sync state. Powers the header and the sync indicator.

```json
[
  {
    "accountId": "9f1c...",
    "displayName": "Current Account",
    "currency": "GBP",
    "connectionStatus": "ACTIVE",
    "lastSyncedAt": "2026-09-06T14:32:11Z",
    "consentExpiresAt": "2026-11-14T09:00:00Z",
    "cadenceTier": "ACTIVE"
  }
]
```

### `GET /api/transactions`

| Parameter | Default | Notes |
| --- | --- | --- |
| `from` / `to` | all | |
| `category` | all | Repeatable |
| `status` | all | `PENDING` / `SETTLED` |
| `search` | — | Substring on description and merchant |
| `page` / `size` | 0 / 50 | Offset pagination, newest first |

```json
{
  "items": [
    {
      "dedupKey": "ptx:tx_00009...",
      "bookedAt": "2026-09-05T18:22:00Z",
      "description": "TESCO STORES 3421",
      "merchantName": "Tesco",
      "amountMinor": -1847,
      "currency": "GBP",
      "status": "SETTLED",
      "category": "Groceries",
      "categorySource": "RULE"
    }
  ],
  "page": 0,
  "size": 50,
  "hasMore": true
}
```

`categorySource` is returned so the UI can distinguish a confident rule match from
an `UNCATEGORIZED` fallback, and so the user knows which rows are worth correcting.

### `GET /api/analytics/spend-by-category`

`from` / `to` default to the last 30 days, including today.

```sql
SELECT category, SUM(-amount_minor) AS total_minor, COUNT(*) AS txn_count
FROM read_model.categorized_transaction
WHERE booked_at >= :from AND booked_at < :to
  AND amount_minor < 0
  AND status = 'SETTLED'
GROUP BY category
ORDER BY total_minor DESC;
```

Computed on read, not pre-aggregated — see
[`02-architecture.md`](02-architecture.md) for why. At a few thousand rows this is
sub-millisecond and always current.

Note `amount_minor < 0`: only money leaving the account counts as spend. Including
incoming transfers would make the totals meaningless.

`status = 'SETTLED'` because pending amounts change. The UI shows pending
transactions in the list but excludes them from spend totals, and says so.

### `GET /api/analytics/spend-over-time`

Same filter and defaults, grouped by `:granularity` in UTC, where granularity is `day`
(the default), `week`, or `month`. Returns a continuous series with zero-filled empty
periods, so the chart does not imply data is missing where nothing was spent.

### `PATCH /api/transactions/{dedupKey}/category`

The only write `query-api` accepts. Body: `{"category": "Groceries"}`.

Writes a `category_override` row and updates the projection in place. The override
row is the durable part — see [`05-events-and-consumers.md`](05-events-and-consumers.md).
Returns `404` if the transaction does not exist.

### `GET /api/categories`

The categories used by merchant rules, plus `UNCATEGORIZED`, for the dropdown.

---

## `ingestion-service` endpoints

Only `POST /admin/replay` exists today. The rest arrive with the TrueLayer connection.

### `POST /connect/start`

Returns the TrueLayer authorisation URL with a generated `state` value, stored
server-side for CSRF validation on return.

### `POST /connect/callback`

Body: `{"code": "...", "state": "..."}`. Validates `state`, exchanges the code
server-to-server, encrypts and stores tokens, fetches the account list, schedules
the first poll.

The authorisation code never leaves the backend after this point, and no token is
ever returned to the browser.

### `POST /accounts/{accountId}/sync`

Sets `next_poll_at = now()` and returns `202 Accepted`. Does not call TrueLayer
inline — see [`04-ingestion.md`](04-ingestion.md) for why. Rate-limited to once per
minute per account.

### `POST /admin/replay`

Body: `{"accountId": "...", "from": "2026-09-01", "to": "2026-10-01"}`. The dates are
optional. Re-publishes history from `raw_transaction`, skipping `DROPPED` rows. Not
exposed in the UI.

---

## Frontend

React with Recharts. Three tabs plus a persistent header; there is no router. The
connect flow will need a `/callback` route.

```mermaid
flowchart LR
    A["Connect"] -->|on success| B["Dashboard"]
    B <--> C["Transactions"]
    B -.->|consent expiring| A

    style B fill:#2d3748,color:#fff
```

### Connect Bank

Today this only shows the seeded connection. The target handles the four states of a connection attempt: not connected, redirecting,
processing callback, connected. Errors have to be legible — "the bank declined the
connection" is useful, a raw OAuth error code is not.

### Dashboard

Spend by category (donut or horizontal bar) and spend over time (bar chart), with a
period selector. Empty state matters here: a newly connected account has no data
until the first poll completes, and the screen should say that rather than render
an empty chart.

### Transaction list

Filterable, paginated, with inline category editing. Pending transactions are shown
visually distinct and excluded from totals, with a note explaining why.

### The sync indicator

The frontend cannot pretend the data is live, because it is not. The header always
shows sync state. Today it shows the last synced time and the consent banner; the other
states need polling:

```mermaid
stateDiagram-v2
    [*] --> Synced
    Synced --> Syncing: Manual sync, or<br/>poll in progress
    Syncing --> Synced: Poll completed
    Synced --> Stale: No successful poll<br/>in 2x expected interval
    Stale --> Synced: Poll completed
    Synced --> ConsentExpiring: consent_expires_at<br/>within 7 days
    ConsentExpiring --> [*]: User reconnects
    Synced --> Error: Connection in ERROR/REVOKED
    Error --> [*]: User reconnects
```

| State | Display |
| --- | --- |
| `Synced` | "Synced 5 min ago" |
| `Syncing` | "Syncing…" with a spinner |
| `Stale` | "Synced 3 hr ago" with a warning tint |
| `ConsentExpiring` | Banner: "Bank connection expires in 5 days. Reconnect to keep syncing." |
| `Error` | Banner: "Can't reach your bank. Reconnect." |

The `ConsentExpiring` banner is the one that matters most. The 90-day expiry is
invisible to the user and, unwarned, the symptom is simply that new transactions
stop appearing — with nothing on screen explaining why.

### State management

Local component state (`useState`), fetched per screen. No Context, no Redux, no Zustand, no React Query — three screens and a handful of endpoints do not need
them, and adding a state library here would be complexity bought with nothing.

Polling for sync status: the header refetches `/api/accounts` every 30 seconds
while mounted, so the "last synced" timestamp stays honest without WebSockets.
