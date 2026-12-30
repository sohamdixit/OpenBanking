# Open Banking Spend Tracker

A personal finance app that collects bank transactions, sorts them into categories and
shows where the money went. It is also a project for learning how to build an
event-driven pipeline with Kafka.

It currently runs on made-up transactions. Connecting a real bank through TrueLayer is
the next step.

## Run it

You need Docker, with ports 3001, 5432, 8080–8082 and 8090 free.

```bash
docker compose up -d --build
```

| URL | What it is |
| --- | --- |
| http://localhost:3001 | Dashboard |
| http://localhost:8080/api/accounts | `query-api` |
| http://localhost:8090 | kafka-ui, for looking at messages |

To stop it and delete its data:

```bash
docker compose down -v
```

## What's built

| Built | Not built yet |
| --- | --- |
| About 75 days of sample transactions | Connecting a bank through TrueLayer |
| Publishing through an outbox and Kafka | Scheduled polling and deduplication |
| Categories from rules, with manual corrections | Matching pending transactions to settled ones |
| Replay, to rebuild categories from stored data | Automated tests |
| Query API and dashboard | |

## Stack

Java 21, Spring Boot 3, Gradle, PostgreSQL 16, Kafka, React and Recharts.

## Working on it

- **Frontend:** run `npm install` and `npm run dev` in `frontend/`. It serves on port 3000
  and uses the API running in Docker.
- **Backend:** run the services in Docker. Kafka is not reachable from outside it.
- **Database:** `infra/postgres/init.sql` only runs on an empty database. After changing
  it, run `docker compose down -v` and start again.
- **Settings:** all optional. Copy `.env.example` to `.env` to change them. Never commit
  `.env`.

There is no login, so do not expose these services to the internet.

## Docs

- [Design](docs/design.md): the requirements, and how it works today
- [TrueLayer plan](docs/truelayer-plan.md): what comes next
- [Decisions](docs/decisions.md): what was chosen, and why
