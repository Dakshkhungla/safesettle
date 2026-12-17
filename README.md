# Safesettle

A transfer engine that cannot double-spend or lose money when the database dies mid-transfer.

Two accounts, one transfer, one rule: every rupee debited is credited somewhere. The system
stays correct when the process dies between the two legs, when a message is delivered twice,
and when two transfers leave the same account at the same instant.

Java 17, Spring Boot 3.3, Postgres, one Kafka topic, Redis, one compose file. Money is a
`bigint` in minor units everywhere: no floats, no doubles, no decimal column without a scale.

## What it proves, and where the proof is

| The question an interviewer asks | The answer | The test that proves it |
| --- | --- | --- |
| The process dies between the debit and the credit | There is no between: both legs are two inserts in one Postgres transaction, so a crash applies the whole transfer or none of it | `CrashBetweenLegsTest.crashBetweenLegsLeavesNothingBehind` (chaos) |
| The same message is delivered twice | Kafka delivers at least once, so the effect is idempotent at the boundary: `statement_entries` is keyed `(transfer_id, account_id)` and inserts `ON CONFLICT DO NOTHING` | `DuplicateDeliveryTest` |
| Two transfers leave the same account at once | Both requests lock the two account rows `FOR UPDATE` in id order, so they queue instead of deadlocking, and the funds check reads a locked row | `ConcurrencyTest.noDoubleSpend`, `ConcurrencyTest.bothDirections` |
| A retry after a timeout moves the money twice | The `Idempotency-Key` row commits in the same transaction as the transfer and stores the response, so a retry gets the stored body back with `replayed: true` | `ConcurrencyTest.sameKeyTwentyTimes`, `TransferApiTest.replay` |
| Kafka is down for ten minutes | Nothing in the money path touches Kafka. The transfer commits with its outbox row; the relay drains when the broker returns | `KafkaOutboxTest.outboxSurvivesBrokerOutage` (chaos) |
| A settled transfer has to be undone | A reversal is a second transaction: a compensating transfer with `reversal_of` set, and the original marked `REVERSED`. Nothing is deleted | `ReversalTest` (5 tests) |

## Architecture

```
Write path    client -> POST /api/v1/transfers -> one Postgres transaction
              (transfer row, 2 ledger rows, 2 balances, idempotency row, outbox row)

Event path    outbox -> relay (FOR UPDATE SKIP LOCKED) -> Kafka transfer-events -> consumer
              (statement rows, ON CONFLICT DO NOTHING)

Read path     GET balance -> Postgres  (Redis in weekend three)
```

One service, not two. The only honest candidate for a second service is the consumer, and
splitting it would put a network hop inside the exact thing this project is about: an atomic
state change and its event. Two databases would mean a distributed transaction, a harder and
different project that would bury the crash story instead of proving it. If asked why not
microservices: name the consumer boundary, say what cutting it costs (a dedupe table and a
saga), and say it was not cut because one transaction is the stronger correctness argument.

**Kafka is not in the money path.** Debit and credit are one Postgres transaction. The outbox
carries the event. That is what makes the three failure stories true instead of decorative.

## Data model

`src/main/resources/db/migration/V1__schema.sql` is the schema, as DDL.

- `accounts` — `id bigint identity`, `code` unique, `currency char(3)`, `balance_minor`,
  `overdraft_minor`, and `CHECK (balance_minor >= -overdraft_minor)`: no overdraft unless a row
  says so, enforced by the database even if application logic is bypassed.
- `transfers` — `id uuid`, from/to, amount, currency, six-state `status`
  (`INITIATED, DEBITED, CREDITED, SETTLED, FAILED, REVERSED`), `failure_code`, `reversal_of`,
  `settled_at`. `two_different_accounts`, `failure_has_code`, `settled_has_time` as constraints.
- `ledger_entries` — one row per leg, `direction` DEBIT/CREDIT, `balance_after`, and
  `UNIQUE (transfer_id, account_id, direction)`: the double-spend guard at the storage layer.
- `idempotency_keys` — `key` primary key, `request_hash`, `transfer_id` unique, and the stored
  `response_status` / `response_body`.
- `outbox` — the event row, written in the money transaction.
- `statement_entries` — the consumer's projection, `PRIMARY KEY (transfer_id, account_id)`.

Indexes, and the query each one serves:

| Index | Serves | Why this shape |
| --- | --- | --- |
| `accounts` primary key | `GET balance`, and the `SELECT ... FOR UPDATE` in every transfer | the lock is a PK lookup, so holding two rows costs almost nothing |
| `accounts.code` unique | seed script and lookup by code | stops two accounts sharing a code |
| `transfers` primary key | `GET /transfers/{id}`, and the row a reversal locks | |
| `idempotency_keys` primary key | the retry lookup; concurrent duplicates queue on it | |
| `idempotency_keys.transfer_id` unique | finds the key behind a transfer when debugging a double charge | |
| `ix_ledger_account (account_id, id)` | statement paging per account, newest first | `id` is monotonic, so the composite gives time order without a sort column |
| `ix_ledger_transfer (transfer_id)` | the reconciler's per-transfer check, reversal lookup | |
| `one_leg_per_account` unique | turns a double post into a constraint failure, not a silent second debit | |
| `ix_outbox_unpublished`, partial on `id WHERE published_at IS NULL` | the relay's scan | partial keeps the index the size of the backlog, not of history |
| `ix_transfers_open`, partial on non-terminal states | the stuck-transfer sweep | settled rows never enter it |

Two indexes deliberately not added: none on `transfers` by account (account history is the
ledger, which is the only authoritative table), and no full index on `outbox.published_at`.

## API

```
POST /api/v1/transfers          Idempotency-Key: <uuid>
{ "fromAccountId": 1, "toAccountId": 2, "amountMinor": 25000, "currency": "INR" }

201 Created   new transfer, settled in the same request
200 OK        retry of a committed key: stored body, replayed: true
400           malformed body, amount not positive, same account both sides, missing key
404           unknown transfer id, or unknown account on either side
409           IDEMPOTENCY_KEY_REUSED: the key exists with a different body
422           INSUFFICIENT_FUNDS: nothing written, key not stored, retry is allowed
503           Postgres unreachable or the transaction died mid-flight; nothing committed
```

```
POST /api/v1/transfers/{id}/reverse   Idempotency-Key: <uuid>, no body
  201  the compensating transfer, settled; the original is now REVERSED
  200  a retry of the same key: the same reversal, replayed: true
  409  ALREADY_REVERSED: a settled transfer can be reversed once
  404  unknown transfer

GET /api/v1/transfers/{id}
GET /api/v1/accounts/{id}/balance     { accountId, balanceMinor, currency, asOf, source, cacheAgeMillis }
GET /admin/reconcile                  drifted accounts with both numbers, and the invariants
```

Errors are `{ "code", "message", "traceId" }`.

The key is honoured like this: the client sends a key once per attempt, not per HTTP call. The
server hashes the canonical body and writes the transfer, its legs, its balances, its outbox
row and the key row in one transaction. A retry finds the key and returns the stored body. A
concurrent duplicate blocks on the key's primary key until the first commits, then is answered
from the stored body. A key reused with a different body is a 409, because the honest answer to
"did my 250 rupee transfer go through" is not "here is the 900 rupee one".

## Correctness rules, as tests

`InvariantChecker` runs the SQL after every test in the suite, so a broken test fails even when
its own assertions pass:

1. debits equal credits, per currency — `InvariantChecker`, every test
2. every stored balance equals the sum of its ledger legs — same, plus `TransferApiTest.reconciliationFindsDrift`
3. no balance below its floor — schema `CHECK`, plus `TransferApiTest.insufficientFunds`
4. one key, one transfer — `ConcurrencyTest.sameKeyTwentyTimes`
5. every transfer ends in exactly one terminal state — the guarded transitions, checked by `InvariantChecker`
6. two legs, one each way, same amount — `InvariantChecker`

Every status change is `UPDATE ... WHERE id = ? AND status = <expected>` with the affected row
count checked, so a double transition fails loudly instead of overwriting.

## The chaos test

`CrashBetweenLegsTest` (tagged `chaos`, run with `mvn -Pchaos test`):

1. a test-only `CrashHook` parks the transaction after the DEBIT leg is written and before the CREDIT leg
2. the test waits for the latch, and first proves the debit is invisible to another session
3. it kills every backend of the test database with `pg_terminate_backend`
4. the client gets a 5xx it can retry; the database holds no transfer, no ledger row, no key, and unchanged balances
5. the retry with the same key creates exactly one transfer

`DuplicateDeliveryTest` calls the listener twice with the same payload, which is exactly what a
redelivery does, and asserts two statement rows, not four.

`KafkaOutboxTest.outboxSurvivesBrokerOutage` (also tagged `chaos`) stops a real broker, posts 20
transfers while it is down, and asserts what the design claims: all 20 return 201, the outbox
holds 20 unpublished rows, the consumer has written nothing. It then restarts the broker and
asserts the outbox drains to zero with 40 statement rows and no duplicated legs.

## How to run it

```
docker compose up -d
./demo.sh
```

`demo.sh` prints both balances, moves 250 rupees, prints them again, repeats the identical call
with the same key, and fails loudly if the second call returns a different transfer.

Tests:

```
mvn test          # fast suite, excludes chaos
mvn -Pchaos test  # the crash test
```

The suite runs against Testcontainers Postgres 16 by default. If `LEDGER_TEST_DB_URL` is set it
uses that database instead, which is how it was run below.

## What actually ran, and what did not

This matters more than the rest of the README. Nothing below is reported as passing unless it
executed.

**Ran for real**

| What | Result |
| --- | --- |
| `mvn verify` fast suite, 28 tests, against a real PostgreSQL 14.25 server and a real Redis 7.2.5 | **28 passed, 0 failed** |
| `mvn -Pchaos test`: crash between the legs, and the broker outage | **2 passed, 0 failed** |
| `KafkaOutboxTest.outboxDrains`, a real in-process Kafka broker | **passed**: outbox drained, 20 statement rows from 10 transfers |
| `CrashBetweenLegsTest` with `pg_terminate_backend` between the legs | **1 passed**: nothing survived, retry with the same key created one transfer |
| `ReversalTest`, 5 tests | **5 passed**: balances restored, both transfers in the ledger, second reversal refused |
| `CacheTest`, 4 tests | **4 passed**: miss then hit, invalidation after commit, 50-reader stampede reaching Postgres at most twice, reversal invalidation |
| `DeadCacheTest`, 2 tests | **2 passed**: a dead cache fails open, and transfers still settle with it dead |
| Benchmarks, `bench/load.py`, 3 runs per configuration | **run**: read path without and with the cache, and transfer throughput, all on this machine |
| `demo.sh` against a running instance on a real Postgres | **PASS**: 500000 -> 475000, replay returned the same transfer id with `replayed: true` |
| `GET /admin/reconcile` after the demo | **healthy: true**, no drifted accounts, debits 625000 = credits 625000 |

**Written but not run here**

| What | Why not |
| --- | --- |
| Testcontainers path of the suite | no Docker in this environment; the suite ran against a real Postgres 14 instead, same SQL, same assertions |
| `docker pause` crash variant | needs Docker; the terminate variant covers the crash |
| A standalone broker in Docker Compose | the compose file starts one, but here Kafka ran in-process through spring-kafka-test, so the compose path itself is unexercised |
| Every benchmark cell | **not run**. No number in this repo was invented; the table below stays empty until a real run fills it |

## Benchmarks

Measured on this machine, not estimated. Everything below ran; nothing is extrapolated.

Machine: 1 vCPU, 1 GB RAM, Ubuntu 22.04, PostgreSQL 14.25 and Redis 7.2.5 both local, JDK 17,
one application instance, load generator on the same machine so its CPU is included in the
numbers. That makes these numbers small and honest rather than impressive and invented.

Load: `bench/load.py`, 50 concurrent workers, 20 seconds per run, three runs per configuration,
median reported. Reads hit `GET /balance` across two accounts; transfers post between nine
funded accounts.

### Balance read: without cache, then with Redis

| Metric | Without cache | With Redis cache |
| --- | --- | --- |
| Throughput, req/s (median of 3) | 641.7 | 1326.7 |
| p50, ms | 69.3 | 36.4 |
| p99, ms | 234.6 | 86.8 |
| Error rate | 0.0% | 0.0% |
| Queries per request | 1.00 | 0.001 |

All three runs, so the variance is visible and not hidden by the median:

| Run | Without cache, req/s | p50 | p99 | With cache, req/s | p50 | p99 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 (cold JVM) | 365.3 | 125.8 | 351.2 | 775.7 | 59.0 | 177.4 |
| 2 | 641.7 | 69.3 | 234.6 | 1326.7 | 36.4 | 86.8 |
| 3 | 1019.6 | 42.8 | 185.5 | 1441.9 | 33.4 | 82.9 |

Queries per request is the delta of the application's own `balance.db.reads` counter across the
run divided by the requests served: 40,701 reads for 40,701 requests without the cache, and 21
reads for 28,700 requests with it, which is the miss rate after the two-second TTL.

The claim this supports is the delta, nothing more: on one small machine, adding the cache took
the median read from 641.7 to 1326.7 requests per second and p99 from 234.6 ms to 86.8 ms at
fifty concurrent readers. It does not support any statement about how many requests per second
this system handles on real hardware.

### Transfer throughput

| Metric | Value (median of 3) |
| --- | --- |
| Throughput, req/s | 191.8 |
| p50, ms | 223.0 |
| p99, ms | 807.5 |
| Error rate | 0.0% |
| 422 insufficient funds | 0 of 11,110 |

Runs: 113.7 / 191.8 / 244.4 req/s, p99 1383.6 / 807.5 / 641.9 ms. Every transfer settled, none
was refused, and `GET /admin/reconcile` reported zero drift after the runs. Writes to one
account serialize on its row lock, which is the honest limit of this design: with nine accounts
and fifty writers, the queue is the cost, not the database.

### The second table in the plan is not applicable to this design

The plan proposed measuring a balance computed from the ledger with and without
`ix_ledger_account`. That experiment does not exist here, because the balance endpoint never
sums the ledger: `accounts.balance_minor` is read by primary key, and the ledger index serves
statement paging and the reconciler instead. Dropping the index to produce a number would have
measured a query the system does not run, so it stays unmeasured rather than invented.

## The LLD artifact

Six diagrams in `docs/lld/`, drawn to be reproduced on a whiteboard in forty minutes, with the
minutes each one is worth. Regenerate them with `python3 docs/lld/make_diagrams.py`.

| Diagram | What it has to carry | Minutes |
| --- | --- | --- |
| `01-entity-model.png` | six tables, and why the balance is stored when the ledger already has it | 8 |
| `02-er-diagram.png` | cardinality, and the two unique constraints that carry the design | 6 |
| `03-schema.png` | columns, primary keys, constraints, and the indexes that matter | 5 |
| `04-api-contract.png` | three endpoints, the key header, and the codes worth naming | 5 |
| `05-state-machine.png` | six states, the arrows, and the thick line around the four that commit together | 6 |
| `06-sequence.png` | client, API, Postgres, outbox, Kafka: once on the happy path, once with a crash between the legs | 10 |

If the rehearsal runs long, the schema box is what to cut: three tables on the board, the other
three named in a sentence.

## The six limits

Stated plainly, because an interviewer will find them anyway.

1. **Writes to one account serialize.** Both transfers lock the same row, so throughput to a
   single hot account is one transaction at a time. Measured here: 191.8 transfers per second
   across nine accounts at fifty writers. A hotter account would need sharding or a queue, and
   that changes the correctness argument.
2. **One Postgres, no failover.** There is no replica and no automatic promotion. A real outage
   stops writes; the design makes the failure safe (nothing commits, the retry is idempotent),
   not available.
3. **Both legs are local.** DEBIT and CREDIT are two inserts in one database, so the intermediate
   states are never visible. The day a leg leaves the bank over an external rail, those states
   become real and a recovery sweep that finishes or reverses a stuck transfer stops being
   hypothetical. That sweep does not exist yet.
4. **The consumer lags.** Statement rows are a projection written after the fact by a relay and a
   consumer. They can be behind, and they can be missing during an outage; the ledger and the
   balances are always right.
5. **The cache is best-effort.** A read can be up to about two and a half seconds stale, which
   the response admits through `source` and `cacheAgeMillis`. It is never an input to a decision.
6. **No authentication, no multi-currency, no key expiry.** The API has no auth, every account is
   INR, and idempotency keys are never deleted, so the table grows forever. Each of those is a
   deliberate omission for a portfolio system, not an oversight, and each would be the first
   thing to add before it touched real money.

## Milestones

- **Weekend one (this code)** — runnable transfer path, no double spend, idempotency,
  duplicate delivery, invariants, the crash test, demo script, compose file.
- **Weekend two (this code)** — outbox relay against a real broker, the broker-outage test,
  the reversal path with its own idempotency, and the reconciliation endpoint.
- **Weekend three (this code)** — Redis on the balance read with the four failure modes, the
  stampede test, measured numbers on a named machine, and the LLD diagrams in `docs/lld/`.
