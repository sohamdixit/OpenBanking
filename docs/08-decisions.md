# 08 — Decisions

A running log. Each entry records what was decided, what it was decided against,
and what it costs — including the entries where the honest answer is "this is here
to demonstrate a pattern."

Status values: **Accepted**, **Superseded**, **Revisit**.

---

### ADR-001 — TrueLayer as the only provider

**Date:** 2026-09-06 · **Status:** Accepted

Use TrueLayer's Data API. Do not call bank APIs directly.

**Why:** Reading account data requires an AISP licence under PSD2. TrueLayer holds
one; obtaining our own is not realistic for a personal project. TrueLayer also
normalises the differences between banks — field names, pagination, error semantics
— which is the actual day-to-day work saved.

**Rejected:** *Plaid* — stronger in the US, and its `SYNC_UPDATES_AVAILABLE`
webhook would have removed the polling problem entirely, but weaker UK Open Banking
coverage. *Enable Banking* — smaller, less documentation. *Direct bank APIs* —
requires the licence we do not have.

**Cost:** Single-provider coupling. Mitigated by mapping to internal event types at
the ingestion boundary, so only one class knows TrueLayer exists (ADR-007).

---

### ADR-002 — Polling, because no transaction webhook exists

**Date:** 2026-09-06 · **Status:** Accepted

Poll TrueLayer on a schedule. Verified directly against TrueLayer's documentation:
neither webhook type notifies of new transactions. Payments API webhooks cover
payment status changes; the Data API async webhook fires when a task *we* submitted
completes. Neither is a push about account activity.

**Why:** There is no alternative with this provider.

**Cost:** Data is near-real-time, not real-time. The UI must display sync state
honestly (see [`06-api-and-frontend.md`](06-api-and-frontend.md)), and the resume wording must not claim "real-time" (ADR-014).

**Consequence:** Because polling is forced, the polling has to be *good* — per-account
cadence, incremental fetch with overlap, deduplication, backoff. See
[`04-ingestion.md`](04-ingestion.md).

---

### ADR-003 — Kafka, to build an event-driven pipeline

**Date:** 2026-09-06 · **Status:** Accepted

Publish transactions to a Kafka topic between ingestion and categorisation.

**Why — honestly:** Building an event-driven pipeline is a goal of this project. Kafka
also decouples the services: ingestion keeps working while categorisation is down, and
the events wait in the topic. At this volume its throughput and fan-out benefits are
not exercised, and a database table would be functionally equivalent.

**Replay is not the reason.** Replay is possible because `raw_transaction` keeps the
full history. It reads from Postgres and re-publishes through Kafka.

**Rejected:** *Replaying from Kafka itself* — it would mean keeping messages forever and
backing up the broker, so there would be two full copies of the history to look after.

**Cost:** A broker to run, at-least-once semantics to absorb, and a dual-write
problem to solve (ADR-004).

**Revisit if:** learning Kafka stops being a goal. The consumer could then read the
outbox directly.

---

### ADR-004 — Transactional outbox

**Date:** 2026-09-06 · **Status:** Accepted

`ingestion-service` never publishes to Kafka directly. It writes the transaction
and an outbox row in one database transaction; a poller publishes from the outbox.

**Why:** Writing to Postgres and publishing to Kafka as two operations is a dual
write. No ordering is safe — publish-first loses the row on a crash, write-first
loses the event, and the failure is silent either way. The outbox collapses it into
one atomic write.

**Rejected:** *Debezium CDC* — the correct production answer, but another container
and Kafka Connect to operate. A polling publisher is ~60 lines. *Kafka
transactions* — do not span Postgres, so they do not solve this.

**Cost:** ~1s publish latency, and at-least-once delivery. Both acceptable;
consumers are idempotent by upsert.

---

### ADR-005 — CQRS for provenance, not performance

**Date:** 2026-09-06 · **Status:** Accepted

Separate `write_model` and `read_model` schemas. Aggregates are computed on read
with plain SQL, **not** pre-computed.

**Why:** The performance argument for CQRS does not apply here — `GROUP BY` over a
few thousand indexed rows is sub-millisecond. Pre-aggregating would solve a problem
that does not exist.

The separation is justified differently: the write side is what the bank told us
(source of truth, never deleted, unrecoverable if lost); the read side is what we
concluded (derived, disposable, rebuildable). That distinction is genuinely useful
at any scale, and it is what makes replay meaningful.

**Cost:** Two schemas, a projection to maintain, and eventual consistency between
them (bounded by outbox latency, ~1s).

**Note:** Stating the performance justification would have been the easier story
and would not survive a follow-up question.

---

### ADR-006 — Postgres for both sides

**Date:** 2026-09-06 · **Status:** Accepted

One instance, two schemas.

**Rejected:** *ClickHouse / DuckDB* — right at hundreds of times this volume; here
a second technology bought for no return. *Separate Postgres instances* — real
isolation, but doubles the operational surface for a logical boundary that schemas
already provide.

**Revisit if:** aggregate queries exceed ~100ms, which would need roughly a
thousandfold increase in data.

---

### ADR-007 — Internal event schema, JSON, keyed by account

**Date:** 2026-09-06 · **Status:** Accepted

Publish an internal `TransactionEvent` record — never the raw TrueLayer payload.
JSON via Jackson, keyed by `account_id`, with a `schemaVersion` field from day one.

**Why not the raw payload:** it would couple every consumer to TrueLayer's schema —
exactly the coupling TrueLayer was adopted to remove (ADR-001).

**Why keyed by account:** Kafka orders within a partition. Pending-to-settled
transitions must be consumed in order, and keying by transaction would let a stale
pending event overwrite a settled one.

**Why JSON not Avro:** a Schema Registry is another container plus a codegen step,
paying for cross-team schema enforcement that does not apply with one producer and
one consumer in one repository. A shared record in `common` already gives
compile-time safety.

**Cost:** Larger messages, no runtime schema enforcement. `schemaVersion` keeps the
migration path open.

---

### ADR-008 — Dedup key not built on TrueLayer's transaction ID

**Date:** 2026-09-06 · **Status:** Accepted

Resolve a `dedup_key` in priority order: `provider_transaction_id`, then
`normalised_provider_transaction_id`, then a synthetic hash of account, date,
amount, currency and normalised description.

**Why:** TrueLayer's `transaction_id` is not guaranteed stable across calls,
particularly across the pending-to-settled transition. Deduplicating on an unstable
identifier is the most common way this class of system grows duplicate rows.

**Cost:** The synthetic fallback can collide — two identical payments to one
merchant on one day merge into a single row. Accepted: it applies only to pending
transactions with no provider ID, and resolves when they settle.

**Depends on verification:** that `provider_transaction_id` is actually populated in
practice. First task in [`09-build-plan.md`](09-build-plan.md).

---

### ADR-009 — Heuristic pending-to-settled matching

**Date:** 2026-09-06 · **Status:** Accepted

When a pending transaction leaves the snapshot, match it to a settled transaction by
account, date proximity, amount tolerance and description similarity. On a match,
mark the pending row `DROPPED` and link it via `settled_by`.

**Why:** A settled transaction frequently arrives with a different ID and a
different amount than its pending form — tips, FX, fuel pre-authorisations. Without
matching, every card payment appears twice.

**Rejected:** *Exact ID matching* — the IDs genuinely differ. *Not handling it* —
duplicate rows in the primary view, which is a visible product defect.

**Cost:** The heuristic is wrong sometimes. Two similar same-day payments to one
merchant can mismatch. The tolerances are guesses needing calibration against real
data.

**Mitigation:** `raw_transaction` retains everything. A bad match is a wrong
projection, not lost data, and is fixed by a corrected rule plus a replay.

---

### ADR-010 — Lookup table for categorisation

**Date:** 2026-09-06 · **Status:** Accepted

A `merchant_rule` table with pattern, match type, category and priority. Cascade:
manual override → rule → provider category → `UNCATEGORIZED`.

**Why:** It works, it is explainable, and the manual override loop turns every
correction into a permanent improvement. An ML classifier needs labelled training
data that does not exist yet — and the override table is that dataset accumulating,
so the upgrade path is real rather than aspirational.

**Cost:** Unknown merchants stay uncategorised until a rule is added. Made visible
rather than hidden: `category_source` is stored, so the `UNCATEGORIZED` rate is
directly queryable.

**Path:** lookup table → rules engine (amount, day, account) → classifier trained on
overrides.

---

### ADR-011 — Manual overrides in their own table

**Date:** 2026-09-06 · **Status:** Accepted

`category_override` is a separate table keyed by `dedup_key`, not a column on
`categorized_transaction`.

**Why:** A replay truncates and rebuilds the projection. Were overrides a column,
every rebuild would silently destroy every correction the user had made — a data
loss bug that would only surface long after the change that caused it. Separate,
they are re-read and re-applied on every rebuild.

**Cost:** One extra lookup per event. Negligible.

---

### ADR-012 — Single-tenant, no application auth

**Date:** 2026-09-06 · **Status:** Accepted

No user accounts, no login, no `users` table. One operator.

**Why:** Building auth on top of the OAuth flow adds real surface area and
demonstrates nothing not already demonstrated. Scoping this out keeps effort on the
ingestion problems, which are the interesting part.

**Cost:** Multi-tenancy later would require a tenant predicate on every query and an
authorisation layer on both APIs. Recorded as a choice so it reads as scoping rather
than an oversight.

**Security note:** the services must therefore never be exposed publicly as-is.

---

### ADR-013 — Docker Compose, three services, no Kubernetes for v1

**Date:** 2026-09-06 · **Status:** Accepted

Compose is the dev and demo target. Three deployables: `ingestion-service`,
`categorization-service`, `query-api`.

**Why Compose:** manifests, ingress, secrets and a cluster are a lot of surface for
three small services and one user. Compose is the real dev loop.

**Why three services** rather than two: different failure modes, different scaling
triggers, and credential containment — only `ingestion-service` can reach TrueLayer
or decrypt tokens. Understanding the seams is a goal of the project.

**Cost:** Three builds, three images, three configs. Accepted.

**Deferred:** K8s manifests that genuinely run on `kind`, added later so the
deployment claim is true — not on the critical path. Also deferred: an API gateway,
so the browser sees one origin instead of two (CORS covers v1).

---

### ADR-014 — Describe this as near-real-time

**Date:** 2026-09-06 · **Status:** Accepted

Do not use "real-time" in the README or on the resume. Use "near real-time" or
"periodic sync."

**Why:** ADR-002 makes real-time impossible with this provider. The claim would not
survive a single follow-up question, and being caught overstating is worse than the
weaker adjective. The reasoning behind the polling design is itself the more
interesting answer.

**Also:** the resume tools line should name TrueLayer only, now that Enable Banking
is not being used.

---

### ADR-015 — Gradle, Java 21, Spring Boot 3

**Date:** 2026-09-06 · **Status:** Accepted

Multi-module Gradle build with a framework-free `common` module.

**Why:** Java 21 is the current LTS. Spring Boot is the decided backend framework.
`common` stays free of Spring so the event contract cannot depend on service
internals.

**Cost:** Gradle over Maven is a preference, not a requirement. Cheap to reverse
now, expensive later.

---

### ADR-016 — AES-GCM token encryption with an environment key

**Date:** 2026-09-06 · **Status:** Accepted

OAuth tokens encrypted at rest with AES-GCM, key from an environment variable, held
only by `ingestion-service`.

**Why:** Plaintext tokens in a database are indefensible even for a personal
project, and this is proportionate to a single-user system.

**Explicitly not production-grade:** a regulated institution would use a KMS or HSM
with key rotation, envelope encryption and audit logging. Stated so the gap is a
known limit rather than an unexamined one.
