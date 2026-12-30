# Open Banking Spend Tracker

A personal finance aggregator that connects to a real UK bank account through
Open Banking, pulls transactions on a schedule, categorises them, and shows where
the money went.

The point of this project is not the dashboard. The dashboard is the excuse. The
point is the **ingestion pipeline behind it** — the part that has to cope with a
provider that will hand you the same transaction twice, change a transaction's ID
after it settles, expire your consent after 90 days, and rate-limit you if you ask
too often.

## In one sentence

Poll TrueLayer for new transactions → write them to a raw store → publish
them as events through Kafka → categorise them → project them into a read model →
serve a dashboard from that read model.

## The stack

| Layer | Choice |
| --- | --- |
| Bank connectivity | TrueLayer Data API, sandbox first (planned) |
| Backend | Java 21, Spring Boot 3, Gradle multi-module |
| Messaging | Apache Kafka (self-hosted via Docker Compose) |
| Storage | PostgreSQL — separate schemas for write side and read side |
| Frontend | React + Recharts |
| Local dev | Docker Compose |
| Testing | JUnit 5, Testcontainers (Postgres + Kafka), WireMock (TrueLayer) (planned) |

Three deployable services: `ingestion-service`, `categorization-service`,
`query-api`.

## Status

**Runnable demo on seeded data.** The pipeline works end to end, from the raw store
through Kafka to the dashboard. The bank connection is not built yet, so
`ingestion-service` loads fixture transactions instead.

| Built | Planned |
| --- | --- |
| Seeded transactions (75 days) | TrueLayer connect flow, tokens and consent expiry |
| Transactional outbox and Kafka publishing | Scheduled polling, deduplication, backoff, manual sync |
| Rule-based categorisation with manual overrides | Pending-to-settled matching |
| Replay from `raw_transaction` | Outbox cleanup, custom metrics, structured logs |
| Query API and dashboard | Automated tests |

The docs below describe the target design, including the planned parts.

## Run it

Requires Docker.

```bash
docker compose up -d --build
```

| URL | What |
| --- | --- |
| http://localhost:3001 | Dashboard |
| http://localhost:8080/api/accounts | `query-api` |
| http://localhost:8090 | kafka-ui |

More in [`docs/07-local-dev.md`](docs/07-local-dev.md).

## How to read these docs

Read them in order. Each one answers a single question.

| Doc | Question it answers |
| --- | --- |
| [`docs/01-overview.md`](docs/01-overview.md) | What is this, and what is Open Banking actually? |
| [`docs/02-architecture.md`](docs/02-architecture.md) | What are the pieces and how do they fit together? |
| [`docs/03-data-model.md`](docs/03-data-model.md) | What is stored, and in what shape? |
| [`docs/04-ingestion.md`](docs/04-ingestion.md) | How do transactions actually get in? (the hard part) |
| [`docs/05-events-and-consumers.md`](docs/05-events-and-consumers.md) | What goes on the topic, and what happens downstream? |
| [`docs/06-api-and-frontend.md`](docs/06-api-and-frontend.md) | What does the user see, and what serves it? |
| [`docs/07-local-dev.md`](docs/07-local-dev.md) | How do I run and test this on my machine? |
| [`docs/08-decisions.md`](docs/08-decisions.md) | Why is it built this way and not some other way? |
| [`docs/09-build-plan.md`](docs/09-build-plan.md) | What order do I build it in? |

Diagrams are Mermaid, so they render inline on GitHub.

## An honest note on scale

This system moves perhaps a few dozen transactions per day for a single user.
Kafka, CQRS and three separate services are **not** required at that volume — a
single Spring Boot app with one Postgres table would do the same job.

They are here deliberately, because the goal is to build and understand a
production-shaped event-driven pipeline. Where a piece is present for that reason
rather than for load, [`docs/08-decisions.md`](docs/08-decisions.md) says so
explicitly. Every architectural choice in this repo also has at least one *real*
technical justification at this scale — if it doesn't, it gets cut.
