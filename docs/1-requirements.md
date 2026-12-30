# 1. Requirements

What the app must do, and the limits it works within. Each
[decision](2-decisions.md) names the ones behind it, and the [design](3-design.md) follows
from those.

## What it must do

| | The system must | Met by | Status |
| --- | --- | --- | --- |
| R1 | Collect transactions from a real bank without anyone pressing a button | [Connecting](4-truelayer-plan.md#2-connect-a-bank) and [polling](4-truelayer-plan.md#3-poll-for-transactions) | Not built |
| R2 | Show each payment once, even after it goes from pending to settled | [Duplicate checks](4-truelayer-plan.md#recognising-duplicates) and [pending matching](4-truelayer-plan.md#4-handle-pending-transactions) | Not built |
| R3 | Not lose a stored transaction when a service crashes | [`raw_transaction`](3-design.md#write_model-what-the-bank-said) and the [outbox](3-design.md#why-the-outbox) | Built |
| R4 | Put transactions into categories, and let the user correct them | [Rules and overrides](3-design.md#choosing-a-category) | Built |
| R5 | Apply new rules to old transactions without asking the bank again, and keep the user's corrections | [Replay](3-design.md#replay) | Built |
| R6 | Show settled spending by category and over time | [Analytics endpoints](3-design.md#api) and [dashboard](3-design.md#dashboard) | Built |
| R7 | Show how fresh the data is, and warn before bank access runs out | [Header and banner](3-design.md#dashboard), then [late-sync warnings](4-truelayer-plan.md#5-tidy-up) | Partly built |
| R8 | Never see the user's bank password, and keep access tokens encrypted | [Connect flow](4-truelayer-plan.md#2-connect-a-bank) | Not built |
| R9 | Start with one command on a clean machine | [Docker Compose](../README.md#run-it) | Built |
| R10 | Teach event-driven design, using Kafka and separate services | [Events](3-design.md#events) | Built |

R10 is a learning goal, not a user need. Without it, one service would be enough, with no
Kafka and no outbox.

## Limits

| | We have to work with |
| --- | --- |
| C1 | Reading bank data needs a licence, so we must go through a licensed provider |
| C2 | The provider does not tell us about new transactions |
| C3 | Bank access ends after 90 days, requests are rate-limited and history is limited |
| C4 | A payment's ID, amount and description can change when it settles |
| C5 | There is one user, with a few dozen transactions a day |

C2 to C4 still need checking against [TrueLayer's sandbox](4-truelayer-plan.md#1-try-the-sandbox).

## Out of scope

Payments, budgets, forecasting, multiple users, live updates and a mobile app.
