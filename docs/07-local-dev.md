# 07 — Local development

## Repository layout

```
OpenBanking/
├── docs/
├── docker-compose.yml
├── .env.example
├── settings.gradle.kts
├── build.gradle.kts
├── common/                      # shared event types, no Spring dependency
├── ingestion-service/
├── categorization-service/
├── query-api/
└── frontend/
```

Gradle multi-module with Java 21 and Spring Boot 3. `common` holds the
`TransactionEvent` records and nothing else — keeping it framework-free means the
event contract cannot accidentally depend on service internals.

Gradle over Maven is a preference, not a requirement, and is cheap to reverse now
and expensive later. Noted in [`08-decisions.md`](08-decisions.md).

---

## Compose topology

```mermaid
flowchart TB
    subgraph infra["Infrastructure"]
        PG[("postgres:16<br/>:5432")]
        KFK["kafka (KRaft)<br/>:9092"]
        KUI["kafka-ui<br/>:8090"]
    end

    subgraph app["Application"]
        ING["ingestion-service :8081"]
        CAT["categorization-service :8082"]
        API["query-api :8080"]
        FE["frontend :3000"]
    end

    ING --> PG
    ING --> KFK
    CAT --> KFK
    CAT --> PG
    API --> PG
    FE --> API
    FE --> ING
    KUI --> KFK
```

Kafka runs in **KRaft mode** — no ZooKeeper. It is one fewer container and is where
Kafka has been heading for several versions.

`kafka-ui` is included deliberately. Being able to see messages on the topic is the
difference between debugging the pipeline and guessing at it.

```bash
docker compose up -d
```

Health check order matters: application services must wait for Postgres and Kafka
to be genuinely ready, not merely started. Use `depends_on` with `condition:
service_healthy` and real healthchecks, otherwise the services crash-loop on first
boot and it looks like a bug in the code.

---

## Configuration

Everything through environment variables. `.env` is gitignored; `.env.example` is
committed with placeholder values.

```bash
TRUELAYER_CLIENT_ID=sandbox-yourapp-xxxx
TRUELAYER_CLIENT_SECRET=
TRUELAYER_ENVIRONMENT=sandbox            # sandbox | live
TRUELAYER_REDIRECT_URI=http://localhost:3000/callback

TOKEN_ENCRYPTION_KEY=                    # base64, 32 bytes

POSTGRES_URL=jdbc:postgresql://postgres:5432/openbanking
POSTGRES_USER=openbanking
POSTGRES_PASSWORD=

KAFKA_BOOTSTRAP_SERVERS=kafka:9092

POLL_INTERVAL_ACTIVE=PT15M
POLL_INTERVAL_DORMANT=PT6H
POLL_OVERLAP_DAYS=3
```

Generate the encryption key with:

```bash
openssl rand -base64 32
```

**No real credentials in the repo, ever** — including in docs, tests, and commit
messages. `.env` is in `.gitignore` from the first commit for this reason.

---

## TrueLayer sandbox

Start in sandbox. It provides test bank connections with generated transaction
data, and no real financial data is involved.

**Verify early** — before writing ingestion logic — that the sandbox actually
returns what the design assumes:

- Does it produce **pending** transactions, and do they settle? The
  pending-to-settled logic in [`04-ingestion.md`](04-ingestion.md) is a substantial
  piece of work built on the assumption that this is observable.
- Are `provider_transaction_id` and `normalised_provider_transaction_id` populated?
  The dedup key priority in [`03-data-model.md`](03-data-model.md) depends on it.
- Is `amount` signed, or is direction carried in `transaction_type`?
- How much history is returned?

The first task in [`09-build-plan.md`](09-build-plan.md) is a throwaway script that
answers these and saves the responses. **Save the raw JSON** — it becomes the
WireMock fixtures, so the exploration is not wasted work.

Moving to live requires TrueLayer approval and a real bank account. Sandbox is
enough to build and demonstrate everything.

---

## Testing

Testing is where a portfolio repo either looks professional or does not, and it is
cheap here relative to how much it is worth.

| Layer | Tool | What it covers |
| --- | --- | --- |
| Unit | JUnit 5 + AssertJ | Dedup key resolution, settle matching, backoff, rule matching |
| Integration | Testcontainers (Postgres) | Outbox atomicity, upsert behaviour, projection writes |
| Integration | Testcontainers (Kafka) | End-to-end publish and consume |
| Provider | WireMock | TrueLayer responses, including failures |
| Contract | Shared `common` module | Producer and consumer share the record — compile-time |

### The tests worth writing first

These correspond exactly to the failure modes the design is built around, and each
one is a claim in these docs made verifiable:

1. **Polling twice creates one row.** The 3-day overlap means real duplicate input
   on every poll. This is the single most important test in the repo.
2. **A pending transaction settling produces one row, not two** — with the settled
   amount, not the pending one.
3. **Failed publish does not lose the event.** Kill Kafka, poll, restore Kafka,
   assert the outbox drains.
4. **Replay reproduces the projection exactly.** Snapshot the read model, truncate,
   replay, assert identical.
5. **Replay preserves manual overrides.** Override a category, replay, assert it
   survived.
6. **Expired consent stops polling** rather than retrying forever.
7. **Refresh token rotation persists the new token.** Losing it breaks the
   connection permanently, which is the worst recoverable bug in the system.

WireMock lets tests 1, 2, 6 and 7 run without touching TrueLayer at all, which also
means the test suite does not consume sandbox rate limit.

### Time

Anything scheduled needs `Clock` injected rather than calling `Instant.now()`
directly. Backoff, cadence, the 90-day consent window and the 7-day pending timeout
are all otherwise untestable without sleeping in tests.

---

## Running without a bank

For frontend work and demos, a seed profile loads fixture transactions directly
into `raw_transaction` and publishes them through the normal outbox path. The whole
pipeline runs with no TrueLayer connection at all.

Worth having early: it decouples frontend progress from sandbox availability, and
makes the demo reproducible.

---

## Observability

Enough to debug the pipeline, not more:

- **Spring Actuator** health endpoints on all three services.
- **Structured JSON logging** with the `accountId` in the MDC, so one account's
  journey is greppable end to end.
- **Counters** worth having: transactions ingested, duplicates skipped, settle
  matches made, settle matches that timed out, `UNCATEGORIZED` rate, poll
  failures by cause.

That last set is not decoration — the duplicate-skip count and the
`UNCATEGORIZED` rate are the two numbers that tell you whether the two hardest
parts of the system are actually working.

No Prometheus or Grafana for v1. Actuator's metrics endpoint plus logs is
proportionate; a dashboard stack is more containers for a system with one user.
