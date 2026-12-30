# 2. Decisions

What was chosen, why, and what it costs. "For" lists the
[requirements and limits](1-requirements.md) behind each one. The [design](3-design.md) shows
how they fit together.

Most were made in September 2026 and still hold at a bank's scale. The ones that had to change
in December 2026 say so.

## Bank connection

### Use TrueLayer

**For:** R1, R14, C1

Reading bank data in the UK needs a licence. TrueLayer has one, and gives every bank the
same API. Plaid was rejected for weaker UK coverage, and Enable Banking for thinner
documentation.

**Trade-off:** we depend on one provider. Only `ingestion-service` knows its format, which
limits what would have to change.

### Poll twice a day, and when the customer opens the app

**For:** R1, R6, C2, C3

TrueLayer has no notification for new transactions, so polling is the only option. *Changed
December 2026:* the plan was every 15 minutes, but the rules allow only 4 background checks a
day. Refreshing when the customer opens the app does not count towards that, so twice a day is
enough.

**Trade-off:** data can be up to 12 hours old when the app opens, until the refresh finishes.

### Do not rely on TrueLayer's transaction ID

**For:** R2, C5

It may change when a payment settles, which would create duplicates. We use the bank's own
ID, or a hash of the details if there isn't one.

**Trade-off:** with the hash, two identical payments on the same day count as one.

### Match pending payments by similarity

**For:** R2, C5

A settled payment can have a different ID and amount from its pending version, so exact
matching would miss it. We compare account, date, amount and description.

**Trade-off:** some matches will be wrong. Both rows are kept, so mistakes can be fixed, but
the error rate must be measured before launch.

### Encrypt tokens with a key from the bank's secret store

**For:** R14

Access tokens must never be stored as plain text. They are encrypted with AES-GCM. *Changed
December 2026:* the key was going to be a plain setting. A secret store controls who can read
it, records each use and lets it be replaced.

**Trade-off:** collecting transactions depends on the secret store being available.

## Pipeline

### Use Kafka

**For:** R4, R10, R12

Imports and rule changes arrive in bursts far larger than normal traffic. Kafka holds them
until they can be processed, and ingestion keeps working while categorisation is down. It also
shares work between copies of a service while keeping each account's events in order.

**Trade-off:** it is one more thing to run. At this scale a queue in Postgres could also work,
but would put the bursts on the database that serves the dashboard.

### Replay from Postgres, not Kafka

**For:** R4

Replay means categorising old transactions again after the rules
change. The `raw_transaction` table in Postgres already keeps the full history, so replay
reads from there. Replaying from Kafka would mean keeping its messages forever and backing them up too.

**Trade-off:** a replay adds load to the database, so it runs a few accounts at a time.

### Publish through an outbox

**For:** R10, R11

Saving to Postgres and sending to Kafka separately can lose events in a crash. Instead, we save
the event in an `outbox` table along with the transaction, and send it from there. Debezium
does the same job, but is another system to run.

**Trade-off:** events arrive about a second later, and sometimes twice. Only one copy can send
at a time, to keep them in order.

### Send our own events, as JSON

**For:** C1

Every bank's data differs, and sending TrueLayer's format would tie every service to it. JSON is easy to read, and both
sides share the same Java classes. Avro would need a schema registry.

**Trade-off:** nothing checks the format at runtime. Events carry a `schemaVersion` to help
with future changes.

## Storage

### Keep bank data and our conclusions apart

**For:** R4

Categories can then be rebuilt without touching the original records. Separate tables would
be enough for that, but separate schemas make the split clear and can have separate logins.

**Trade-off:** there are two schemas, and the second lags by about a second.

### Calculate totals on request

**For:** R5, R9

A total covers one customer, who has about 2,200 transactions. A test over 36,500 rows took
about 10 ms, so stored totals would add work for no benefit.

**Trade-off:** reports across all customers would be slow. Those belong in the bank's own
analytics system.

### Use one Postgres database

**For:** R11, R12

It can hold the expected 219 million transactions. A standby copy takes over if the server
fails.

**Trade-off:** heavy imports and the dashboard share one server. If a load test shows a
problem, move the read model to its own.

### Change tables with Flyway

**For:** R8, R11

*Changed December 2026:* the demo uses one script, `init.sql`, and changing a table means
deleting the database. Real customer data must survive changes.

**Trade-off:** large changes take several small releases.

## Categories

### Use rules, not machine learning

**For:** R3

Rules are simple, and you can always see why a category was chosen. There is no training
data yet, but manual corrections could become some.

**Trade-off:** an unknown merchant stays uncategorised until someone adds a rule.

### Keep manual corrections in their own table

**For:** R3, R4

A replay rewrites the categorised rows, so corrections stored there would be lost.

**Trade-off:** one extra lookup per event.

## App

### Split into three services

**For:** R12, R14

They have different loads, so each can have its own number of copies. Only one of them can
reach the bank tokens.

**Trade-off:** there are three things to build and configure, instead of one.

### Use the bank's own login

**For:** R13

*Changed December 2026:* the first version had one user and no login. Customers already have a
login at the bank, so we use that instead of building one. Every query is limited to the
logged-in customer.

The demo has a stand-in that issues the same kind of signed token, without a password. The
queries trust only the token, so they stay the same when the bank's login replaces it.

**Trade-off:** we depend on the bank's login being available.

### Run at least two copies of everything

**For:** R8, R11

*Changed December 2026:* one machine running Docker Compose cannot be available 99.9% of the
time. In production, each service runs as two or more copies on the bank's own container
platform, with a Postgres standby and three Kafka servers. Docker Compose stays for local work.

**Trade-off:** it costs more to run, and needs a team to look after it.

### Use Gradle, Java 21 and Spring Boot 3

**For:** no requirement; these are preferences

Java 21 is a long-term support release. Gradle over Maven is a personal preference.
