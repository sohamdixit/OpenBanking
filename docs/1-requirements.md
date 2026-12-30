# 1. Requirements

A spending tracker that a UK bank offers its customers. They connect accounts they hold at
any bank, and see where their money goes.

This page says what the system must do, how much traffic to expect and the limits it works
within. The [decisions](2-decisions.md) and [design](3-design.md) follow from it.

The code in this repo is a demo, not the finished system. The last column shows how far it
gets; the [build plan](4-build-plan.md) covers the rest.

## What customers need

| | The system must | In the demo |
| --- | --- | --- |
| R1 | Collect transactions from a customer's banks without them doing anything | No |
| R2 | Show each payment once, even after it goes from pending to settled | No |
| R3 | Put transactions into categories, and let customers correct them | Yes |
| R4 | Apply new rules to everyone's old transactions within 30 days, without asking the banks again, and keep customers' corrections | One account at a time |
| R5 | Show settled spending by category and over time | Yes |
| R6 | Show how fresh the data is, and refresh it when a customer opens the app | Shows it only |
| R7 | Let customers disconnect a bank, and delete their data within 30 days | No |

## How well it must run

| | The system must | In the demo |
| --- | --- | --- |
| R8 | Be available 99.9% of the time, which allows about 43 minutes down a month | No |
| R9 | Answer 95% of dashboard requests within 500 ms | Not tested under load |
| R10 | Show a transaction within 10 seconds of receiving it, in normal traffic | Not tested under load |
| R11 | Lose nothing already saved if a service or server fails | Survives a service crash only |
| R12 | Handle twice the expected peak | No |

## Keeping data safe

| | The system must | In the demo |
| --- | --- | --- |
| R13 | Log customers in through the bank, and only ever show them their own data | Yes, with a stand-in login |
| R14 | Never see a customer's password for another bank, and encrypt access tokens | No |
| R15 | Record every time staff access customer data | No |

## Expected scale

This assumes 100,000 customers use the feature: a smaller bank, or the first rollout at a
larger one. The bold rows are assumptions to replace with the bank's own figures. The rest are
worked out from them.

| | Average | Busiest |
| --- | --- | --- |
| **Customers** | 100,000 | |
| **Connected accounts** | 2 per customer, 200,000 in total | |
| **New transactions** | 3 per customer a day: 300,000, or 3.5 a second | 35 a second |
| **Customers opening the app** | 30,000 a day, twice each | |
| **Dashboard requests** | 10 per visit: 600,000 a day, or 7 a second | 70 a second |
| **New customers** | | 2,000 a day at launch |
| Importing their history | | 4.4 million transactions a day, or 51 a second |
| Applying new rules to everyone | | 84 transactions a second for 30 days |
| Requests to TrueLayer | 1 million a day, or 12 a second | 37 a second |
| Stored transactions | 219 million, covering 2 years | |

"Busiest" is 10 times the average unless it says otherwise. Requests to TrueLayer assume 2
background checks per account a day, plus one each time a customer opens the app. Each check
makes 2 requests, for settled and pending transactions.

New transactions, imports and rule changes can overlap, which adds up to about 170 events a
second. R12 doubles that to **340 a second**, so that is what the pipeline must handle.

### What this means for the design

| Choice | Does it fit this scale? |
| --- | --- |
| [Kafka](2-decisions.md#use-kafka) | Yes. It holds the bursts from imports and rule changes until they can be processed. |
| [Three services](2-decisions.md#split-into-three-services) | Yes. Collecting, categorising and serving have different loads, so each can have its own number of copies. |
| [Outbox](2-decisions.md#publish-through-an-outbox) | Yes, with batches of 1,000. It sends at most 100 events a second today. |
| [One Postgres database](2-decisions.md#use-one-postgres-database) | Yes. It needs roughly 500 GB, at about 2 KB for each transaction, which one server can hold. |
| [Totals calculated on request](2-decisions.md#calculate-totals-on-request) | Yes. Each total covers one customer, who has about 2,200 transactions. |

The design shows [how each part handles this traffic](3-design.md#handling-the-expected-traffic).
These are mostly calculations, so a load test must confirm them before launch.

At around 1 million customers the design would need another look, starting with the outbox and
the single database.

## Limits

| | We have to work with |
| --- | --- |
| C1 | Reading data from other banks needs regulatory permission, and every bank's API differs |
| C2 | TrueLayer does not tell us about new transactions |
| C3 | Without the customer present, an account may be checked [at most 4 times in 24 hours](https://handbook.fca.org.uk/techstandards/PS/2021/2021_01/chapter-v/section-2/040.html) |
| C4 | Customers must [confirm every 90 days](https://www.openbanking.org.uk/news/fca-publishes-changes-to-90-day-reauthentication-rules/) that they still want to share their data |
| C5 | A payment's ID, amount and description can change when it settles |
| C6 | Transactions are personal data, so UK data protection law applies |

C2 and C5 still need checking in [TrueLayer's sandbox](4-build-plan.md#1-try-the-sandbox). The
bank's compliance team should confirm C1, C3, C4 and C6.

## Out of scope

Payments, budgets, forecasting and business accounts.

## Questions for the bank

- Are the customer numbers above right?
- Should accounts held at this bank come straight from its own systems? That would be faster
  and cheaper than going through TrueLayer.
- Does the bank already have permission to read data from other banks?
- Is two years of history the right amount to keep?
