# Open Banking Spend Tracker

A spending tracker that a bank could offer its customers. It collects their transactions
through Open Banking, sorts them into categories and shows where the money went.

This repo is a small working demo of that design. It runs on made-up transactions for two
sample customers, and is not ready for real ones. The [build plan](docs/4-build-plan.md) lists what is
missing.

## Run it

You need Docker, with ports 3001, 5432, 8080–8082 and 8090 free.

```bash
docker compose up -d --build
```

| URL | What it is |
| --- | --- |
| http://localhost:3001 | Dashboard. Log in as Alex or Sam. |
| http://localhost:8090 | kafka-ui, for looking at messages |

To stop it and delete its data:

```bash
docker compose down -v
```

## What's built

| Built | Not built yet |
| --- | --- |
| About 75 days of sample transactions | Connecting a bank through TrueLayer, and polling it |
| Publishing through an outbox and Kafka | The bank's real login. The demo has a stand-in with no password. |
| Categories from rules, with manual corrections | Matching pending transactions to settled ones |
| Replay, to rebuild categories from stored data | Staff login for `/admin/replay` |
| Query API and dashboard, showing customers only their own data | Running more than one copy |

## Stack

Java 21, Spring Boot 3, Gradle, PostgreSQL 16, Kafka, React and Recharts.

## Test it

You need Docker and Java 21.

```bash
./gradlew test
```

The tests use real Postgres and Kafka containers to check that:

- a customer can only read and change their own data
- a replay rebuilds the same data and keeps manual corrections
- events saved while Kafka is down arrive once it is back

## Working on it

- **Frontend:** run `npm install` and `npm run dev` in `frontend/`. It serves on port 3000
  and uses the API running in Docker.
- **Backend:** run the services in Docker. Kafka is not reachable from outside it.
- **Database:** `infra/postgres/init.sql` only runs on an empty database. After changing
  it, run `docker compose down -v` and start again.
- **Settings:** all optional. Copy `.env.example` to `.env` to change them. Never commit
  `.env`.

Anyone can log in as either sample customer, so do not expose these services to the internet
or use real data.

## Docs

Read them in this order:

1. [Requirements](docs/1-requirements.md): what a bank would need, at what scale
2. [Decisions](docs/2-decisions.md): what was chosen to meet them, and why
3. [Design](docs/3-design.md): how it works
4. [Build plan](docs/4-build-plan.md): what must change before a bank could use it
