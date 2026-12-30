# 09 — Build plan

> The demo was built ahead of this order: stages 1, 4, 5, 6 and 8 run on seeded data,
> without their tests. Stages 0, 2, 3 and 7 need TrueLayer and are not started. See
> [Status](../README.md#status).

Ordered so that something works end to end early, and the riskiest unknown is
resolved before anything is built on top of it.

```mermaid
flowchart LR
    S0["0<br/>Sandbox<br/>recon"] --> S1["1<br/>Skeleton<br/>+ Compose"]
    S1 --> S2["2<br/>OAuth<br/>connect"]
    S2 --> S3["3<br/>Poll +<br/>dedup"]
    S3 --> S4["4<br/>Outbox<br/>+ Kafka"]
    S4 --> S5["5<br/>Categorise<br/>+ project"]
    S5 --> S6["6<br/>Query API<br/>+ dashboard"]
    S6 --> S7["7<br/>Pending →<br/>settled"]
    S7 --> S8["8<br/>Replay"]
    S8 --> S9["9<br/>Polish"]

    style S0 fill:#744210,color:#fff
    style S7 fill:#744210,color:#fff
    style S8 fill:#22543d,color:#fff
```

Amber steps are the ones carrying real risk. Green is the one that proves the read
model really is disposable.

---

## Stage 0 — Sandbox reconnaissance

**Before writing anything else.** A throwaway script that connects to the TrueLayer
sandbox and dumps raw responses to disk.

Answer, with evidence:

- [ ] Does the sandbox produce **pending** transactions, and do they settle?
- [ ] Is `provider_transaction_id` populated? `normalised_provider_transaction_id`?
- [ ] Is `transaction_id` stable across two calls for the same transaction?
- [ ] Is `amount` signed, or is direction in `transaction_type`?
- [ ] Is `merchant_name` populated, or only `description`?
- [ ] Is `transaction_category` present, and what are its values?
- [ ] How much history is returned?

**Why first:** ADR-008 (dedup key priority) and ADR-009 (settle matching) are both
substantial pieces of work resting on assumptions about these fields. If
`provider_transaction_id` is absent, or the sandbox never produces pending
transactions, the design changes — and it is much cheaper to learn that now.

**Save every raw response.** They become the WireMock fixtures, so none of this is
throwaway except the script.

**Done when:** every box is ticked with a saved JSON file behind it, and any
assumption in [`03-data-model.md`](03-data-model.md) or
[`04-ingestion.md`](04-ingestion.md) contradicted by reality has been corrected in
the docs.

---

## Stage 1 — Skeleton and Compose

Gradle multi-module: `common`, three services, all returning healthy. Compose
brings up Postgres, Kafka, kafka-ui and the three services. `init.sql` creates both
schemas.

**Done when:** `docker compose up` on a clean checkout gives three healthy
actuator endpoints and kafka-ui loads.

Get the healthcheck ordering right here rather than fighting crash loops later.

---

## Stage 2 — OAuth connect flow

`POST /connect/start`, `POST /connect/callback`, token encryption, account
discovery. Minimal React connect screen.

**Done when:** clicking "Connect bank" completes the sandbox flow and writes a
`bank_connection` plus `account` rows, with encrypted tokens and
`consent_expires_at` set to grant time + 90 days.

**Test:** refresh token rotation persists the new token (test 7 in
[`07-local-dev.md`](07-local-dev.md)). Losing it breaks the connection permanently.

---

## Stage 3 — Polling and deduplication

The scheduler, the `next_poll_at` claim query with `SKIP LOCKED`, incremental fetch
with 3-day overlap, dedup key resolution, upsert into `raw_transaction`, watermark
advance, backoff.

**Done when:** transactions appear in `raw_transaction` automatically, and polling
repeatedly does not create duplicates.

**Test:** polling twice creates one row — the most important test in the repo.
Also: a failed poll does not advance the watermark.

At this point there is no Kafka and no UI. That is fine: the hard part is working.

---

## Stage 4 — Outbox and Kafka

Outbox rows written in the same transaction as raw rows. Outbox poller publishing
to the `transactions` topic. Kafka runs in Compose; `ingestion-service` declares the
topic.

**Done when:** events are visible in kafka-ui as transactions are ingested, and
only changed transactions produce events — the overlap must not flood the topic.

**Test:** stop Kafka, poll, restart Kafka, assert the outbox drains and nothing is
lost.

---

## Stage 5 — Categorisation and projection

`categorization-service` consuming, the rule cascade, upsert into
`categorized_transaction`. Seed 20–30 merchant rules for common UK merchants.

**Done when:** categorised rows appear in `read_model` automatically, and
redelivering an event does not duplicate or corrupt a row.

---

## Stage 6 — Query API and dashboard

Read endpoints, the two analytics queries, the transaction list, Recharts
visualisations, the sync indicator.

**Done when:** a bank connects and, without any manual step, spend appears on a
chart. **This is the first end-to-end demo.**

Include the sync indicator now, not later — it is the honest representation of
ADR-002 and is easy to skip and never return to.

---

## Stage 7 — Pending to settled

The pending snapshot reconciliation, settle matching, `TransactionSettled` and
`TransactionDropped` events, projection swap.

**Done when:** a transaction observed as pending and later settled appears exactly
once, with the settled amount.

**Why this late:** it is the most intricate logic in the system and depends on
Stage 0's findings. Everything before it works without it — pending transactions
simply appear as separate rows until this stage fixes that.

If Stage 0 showed the sandbox does not produce pending transactions, this stage is
built against WireMock fixtures constructed by hand, and validated against live data
later.

---

## Stage 8 — Replay

`POST /admin/replay`, re-publishing from `raw_transaction` in original order.

**Done when:** the read model can be truncated and fully rebuilt with no TrueLayer
calls, manual overrides intact.

**Test:** snapshot the projection, truncate, replay, assert identical apart from `id`
and `projected_at`. Then
override a category, replay again, assert the override survived.

**This stage is not optional.** ADR-005 calls the projection disposable. That is only
true if replay works.

---

## Stage 9 — Polish

- Consent expiry warning banner (7 days out) — the highest-value remaining item,
  because silent expiry is the worst failure mode in the product
- Empty and error states throughout
- Metrics: duplicates skipped, settle match rate, `UNCATEGORIZED` rate
- README with screenshots
- Optional: `kind`-runnable K8s manifests, so the deployment claim is true

---

## Sequencing notes

**Why sandbox recon before code:** three design decisions rest on unverified
assumptions about TrueLayer's response shape. Finding out at Stage 7 is expensive.

**Why dedup before Kafka:** deduplication is the correctness foundation. Kafka on
top of an ingestion layer that produces duplicates just distributes the problem.

**Why the dashboard before pending-to-settled:** an end-to-end demo at Stage 6 is
worth more than perfect correctness in a system nobody can see. Duplicate pending
rows are a visible, explainable, temporary flaw.

**Why replay last:** it needs the full pipeline to exist before it can be
demonstrated — but it is what makes the write/read split worth having, so it should not
slip.

---

## Things most likely to go wrong

| Risk | Mitigation |
| --- | --- |
| Sandbox does not produce pending transactions | Stage 0 finds out. Fall back to hand-built WireMock fixtures. |
| `provider_transaction_id` absent | Stage 0 finds out. Synthetic key becomes primary; ADR-008 gets rewritten. |
| Live TrueLayer access needs approval that does not arrive | Sandbox demonstrates everything. Not on the critical path. |
| Settle matching tolerances are wrong | Log every match with its inputs. Tune from observed data, not guesses. |
| Kafka container instability locally | KRaft mode, pinned image version, real healthchecks. |
| Scope creep into budgets and forecasting | Non-goals are written down in [`01-overview.md`](01-overview.md). |
