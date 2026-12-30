# 2. Decisions

What was chosen, why, and what it costs. All were made in September 2026 unless noted.
"For" lists the [requirements and limits](1-requirements.md#what-it-must-do) behind each one. The
[design](3-design.md) shows how they fit together.

## Bank connection

### Use TrueLayer

**For:** R1, C1

Reading bank data in the UK needs a licence. TrueLayer has one, and gives every bank the
same API. Plaid was rejected for weaker UK coverage, and Enable Banking for thinner
documentation.

**Trade-off:** we depend on one provider. Only `ingestion-service` knows its format, which
limits what would have to change.

### Poll for transactions

**For:** R1, C2

TrueLayer has no notification for new transactions, so polling is the only option.

**Trade-off:** data can be minutes or hours old, so the dashboard shows the last sync time.

### Do not rely on TrueLayer's transaction ID

**For:** R2, C4

It may change when a payment settles, which would create duplicates. We use the bank's own
ID, or a hash of the details if there isn't one.

**Trade-off:** with the hash, two identical payments on the same day count as one.

### Match pending payments by similarity

**For:** R2, C4

A settled payment can have a different ID and amount from its pending version, so exact
matching would miss it. We compare account, date, amount and description.

**Trade-off:** some matches will be wrong. Both rows are kept, so mistakes can be fixed.

### Encrypt tokens with a key from the environment

**For:** R8

Bank tokens should never be stored as plain text. AES-GCM with one key is enough for a
single user.

**Trade-off:** the key is not rotated or audited. A real financial product would use a key
management service.

## Pipeline

### Use Kafka

**For:** R10, the learning goal. No user need requires it.

The goal is to learn to build an event-driven pipeline. Kafka also lets ingestion keep
working while categorisation is down.

**Trade-off:** it is one more thing to run, and far more than this amount of data needs. A
database table would do the same job.

### Replay from Postgres, not Kafka

**For:** R5, C3

*December 2026.* Replay means categorising old transactions again after the rules
change. The `raw_transaction` table in Postgres already keeps the full history, so replay
reads from there. Replaying from Kafka would mean keeping its messages forever and backing them up too.

**Trade-off:** replay is not a reason to have Kafka.

### Publish through an outbox

**For:** R3, R10

Without Kafka this would not be needed. Saving to Postgres and sending to Kafka separately can lose events in a crash. Instead, we save
the event in an `outbox` table along with the transaction, and send it from there. Debezium does the same job, but is another
system to run.

**Trade-off:** events arrive about a second later, and sometimes twice.

### Send our own events, as JSON

**For:** R10

Sending TrueLayer's format would tie every service to it. JSON is easy to read, and both
sides share the same Java classes. Avro would need a schema registry.

**Trade-off:** nothing checks the format at runtime. Events carry a `schemaVersion` to help
with future changes.

## Storage

### Keep bank data and our conclusions apart

**For:** R5, R10

Categories can then be rebuilt without touching the original records. Separate tables would
be enough for that; separate schemas make the split clear, and show how a read model works.

**Trade-off:** there are two schemas, and the second lags by about a second.

### Calculate totals on request

**For:** R6, C5

There are only a few thousand rows, so stored totals would add work for no benefit.

**Trade-off:** this would need another look with far more data.

### Use one Postgres database

**For:** R9, C5

It handles both schemas easily. An analytics database such as ClickHouse would only help
with far more data.

**Trade-off:** the split between the schemas is a convention. All services share one login.

### Create tables with `init.sql`

**For:** R9

A single script is simpler than a migration tool while the data is disposable.

**Trade-off:** changing a table means deleting the database. Switch to Flyway before storing
real bank data.

## Categories

### Use rules, not machine learning

**For:** R4

Rules are simple, and you can always see why a category was chosen. There is no training
data yet, but manual corrections could become some.

**Trade-off:** an unknown merchant stays uncategorised until someone adds a rule.

### Keep manual corrections in their own table

**For:** R4, R5

A replay rewrites the categorised rows, so corrections stored there would be lost.

**Trade-off:** one extra lookup per event.

## App

### Split into three services

**For:** R8, R10

They do different jobs, and only one needs access to bank tokens. Learning to work across
services is also a goal.

**Trade-off:** there are three things to build and configure, where one would be enough.

### No login

**For:** C5

The app has one user, and the interesting work is in the pipeline.

**Trade-off:** it must not be exposed to the internet. Supporting more users would mean
changing every query.

### Run with Docker Compose

**For:** R9

One command starts everything. Kubernetes would be too much for one user.

**Trade-off:** the browser will talk to two services once banks can be connected, because
there is no gateway in front.

### Use Gradle, Java 21 and Spring Boot 3

**For:** no requirement; these are preferences

Java 21 is a long-term support release. Gradle over Maven is a personal preference.
