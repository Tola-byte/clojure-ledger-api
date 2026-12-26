# System design: clojure-ledger-api

How this ledger works as a backend system, why each decision was made, and what breaks at scale. `LEARNING.md` walks through the code file by file. This document stays at the architecture level.

## 1. What the system does

A **double-entry ledger**: the core of any wallet, bank or payments product.

- **Accounts** hold money (a user's wallet, a company's revenue account, a fees account).
- A **transfer** moves money. It is made of **entries**: debits (money out) and credits (money in).
- **The golden rule:** in every transfer, total debits equal total credits. Money is never created or destroyed, only moved.
- **The balance** of an account is the sum of its credits minus its debits.

Example: Ada pays Bola ₦5,000 (500,000 kobo).

| Entry | Account | Direction | Amount (kobo) |
|---|---|---|---|
| 1 | Ada | debit | 500,000 |
| 2 | Bola | credit | 500,000 |

Debits 500,000 = credits 500,000, so the transfer is balanced and allowed.

## 2. Architecture at a glance

```
  Client (curl, mobile app, another service)
     |
     |  HTTP + JSON   (Idempotency-Key header on POST /transfers)
     v
+-------------------------------------------------------------+
|  Jetty (HTTP server, thread pool)                            |
|     v                                                        |
|  Middleware "onion"  (ledger.app)                            |
|     content negotiation -> JSON decode -> error handling     |
|     -> inject datasource                                     |
|     v                                                        |
|  Router (reitit): path + method -> handler                   |
|     v                                                        |
|  Handlers (ledger.handlers)   HTTP in, HTTP out              |
|     |          \                                             |
|     v           v                                            |
|  Domain         Store (ledger.store)   all SQL               |
|  (ledger.domain)  |                                          |
|  pure rules:      |  next.jdbc + HoneySQL                    |
|  validation,      v                                          |
|  balancing    HikariCP connection pool (10 reusable conns)   |
+-------------------------------------------------------------+
                    |
                    v
            PostgreSQL 16  (Docker, port 5433)
            tables: accounts, transfers, entries, schema_migrations
```

**One-line version:** a stateless HTTP service in front of PostgreSQL. All the state, and all the guarantees, live in the database.

### The layers and why they're separate

| Layer | File | Knows about HTTP? | Knows about SQL? | Why separate |
|---|---|---|---|---|
| Routing and middleware | `app.clj` | yes | no | cross-cutting concerns in one place |
| Handlers | `handlers.clj` | yes | no | turn outcomes into status codes |
| Domain | `domain.clj` | no | no | pure functions: easiest code to test and reason about |
| Store | `store.clj` | no | yes | every query in one file; transactions live here |
| DB and migrations | `db.clj` | no | yes | pool and schema evolution |

This is the "functional core, imperative shell" pattern. Rules like "a transfer must balance" are pure functions (data in, answer out). The database calls sit around them. The domain tests run in milliseconds with no database.

**Tradeoff:** more files and indirection than one big handler. It pays off as soon as you need to test rules without a database, or swap the HTTP layer (for example, consume transfers from Kafka instead).

## 3. Data model

```
accounts                transfers                        entries
---------               -----------------------          ------------------------------
id  (PK)  <---------+   id  (PK)  <----------------+     id          (PK)
name                |   idempotency_key  UNIQUE    +---- transfer_id (FK -> transfers)
created_at          |   description                      account_id  (FK -> accounts)
                    +-----------------------------------  direction   'debit' | 'credit'
                        created_at                       amount      BIGINT > 0
                                                         created_at

indexes: entries(account_id, id), entries(transfer_id)
```

### Decisions in the schema

**1. Money is `BIGINT` in minor units (kobo, cents), never floats.**
`0.1 + 0.2` in floating point is `0.30000000000000004`. In a ledger, that is lost money. Integers are exact. The upper bound in validation (1 trillion kobo) keeps sums far from the 64-bit limit.

**2. No `balance` column. Balances are derived by summing entries.**

| | Derived (this project) | Stored balance column |
|---|---|---|
| Correctness | can never disagree with entries | can drift if any code path forgets to update it |
| Read cost | O(number of entries) per balance query | O(1) |
| Write cost | just insert entries | insert entries **and** update balance (needs locking) |
| Audit | the history *is* the truth | need entries anyway to explain the number |

This is DDIA chapter 11's idea of an **event log as the source of truth**, with the balance as a **derived view**. At small scale, deriving is simplest and safest. Section 7 covers what changes at scale.

**3. Entries are append-only.**
Nothing updates or deletes an entry. A mistake is fixed with a **new reversing transfer** (`EXERCISES.md` has a reversal exercise). This gives you a complete audit trail for free, which regulators and accountants require.

**4. Constraints in the database, not only in code.**
`CHECK (amount > 0)`, `CHECK (direction IN (...))`, foreign keys and `UNIQUE (idempotency_key)`. The app validates too, but the database is the last line of defence: a bug or a manual SQL session can't insert a negative amount.

**5. Indexes match the queries.**
`entries(account_id, id)` serves both "sum this account's entries" and "list this account's entries in order" with one index. `entries(transfer_id)` serves "show me a transfer's entries".

## 4. The important flow: POST /transfers

```
Client                     Handler                    Store (one DB transaction)          Postgres
  |  POST /transfers         |                            |                                  |
  |  Idempotency-Key: abc    |                            |                                  |
  |------------------------->|                            |                                  |
  |                          | 1. validate key length     |                                  |
  |                          | 2. validate shape (Malli)  |                                  |
  |                          | 3. balanced? 2+ accounts?  |                                  |
  |                          |    (pure domain funcs)     |                                  |
  |                          |--------------------------->| BEGIN                            |
  |                          |                            | 4. do all accounts exist?  ----->|
  |                          |                            | 5. INSERT transfer               |
  |                          |                            |    ON CONFLICT (key) DO NOTHING ->|
  |                          |                            |    row returned? new transfer    |
  |                          |                            |    nothing?      key seen before |
  |                          |                            | 6a. new: INSERT entries -------->|
  |                          |                            | 6b. seen: load original -------->|
  |                          |                            | COMMIT                           |
  |                          |<---------------------------| {:outcome :created/:replayed/...}|
  |                          | 7. map outcome -> status   |                                  |
  |<-------------------------| 201 / 201 + Idempotent-Replayed / 422                         |
```

Status codes:

| Situation | Status |
|---|---|
| New transfer posted | 201 |
| Same key, same body (a retry) | 201 with the original body + `Idempotent-Replayed: true` |
| Same key, different body (client bug) | 422 `idempotency_key_reused` |
| Debits ≠ credits, or only one account | 422 |
| Malformed body | 400 |
| Account doesn't exist | 422 `unknown_accounts` |

**Note:** the store returns an *outcome map* instead of throwing exceptions, and the handler decides the HTTP status. The store has no idea HTTP exists.

## 5. Idempotency: the most important idea here

**The problem:** a client sends "pay Bola ₦5,000". The network drops before the response arrives. Did it go through? The client can't know, so it retries. Without protection, Bola gets paid twice.

**The fix:** the client generates a unique key per *intended* operation (a UUID) and sends the same key on every retry. The server guarantees one key = at most one transfer.

### Why a UNIQUE constraint and not "check, then insert"

The naive version has a race:

```
Request A: SELECT ... WHERE key='abc'   -> not found
Request B: SELECT ... WHERE key='abc'   -> not found     (A hasn't inserted yet)
Request A: INSERT transfer 'abc'        -> ok
Request B: INSERT transfer 'abc'        -> ok            DOUBLE PAYMENT
```

This is a **check-then-act race**. DDIA chapter 7 discusses it as the root of write skew and phantoms. Two transactions each read something, decide based on it, then write, and neither sees the other's write.

With `UNIQUE` + `INSERT ... ON CONFLICT DO NOTHING`:

```
Request A: BEGIN; INSERT 'abc'          -> inserted (holds the index entry)
Request B: BEGIN; INSERT 'abc'          -> WAITS for A to commit or roll back
Request A: insert entries; COMMIT
Request B: conflict -> inserts nothing -> loads A's transfer -> returns it as a replay
```

The database's unique index is the single arbiter. It doesn't matter how many app servers you run. This is exactly what `api_test.clj` proves by firing **10 identical requests at once** and checking that one transfer exists.

**Edge cases worth knowing:**
- If A **rolls back** (for example, it crashed), B's insert proceeds and B becomes the real transfer. Correct: nothing was committed, so nothing was paid.
- A missing key is allowed (`NULL` never conflicts in a unique index), so such requests are not protected. A real payments API would **require** the header on money-moving endpoints.
- Keys are stored forever here. Stripe expires them after 24 hours to bound storage, at the cost of no protection for retries after that window.

## 6. Transactions and atomicity

`jdbc/with-transaction` wraps steps 4 to 6 in `BEGIN ... COMMIT`. If anything throws, Postgres rolls everything back.

That gives you **atomicity** (the A in ACID, DDIA chapter 7): either the transfer row **and all its entries** exist, or none do. You can never have a debit without its matching credit, even if the server dies mid-request.

**Isolation level:** Postgres's default, **Read Committed**. That is enough here because:
- the only check-then-act race (the idempotency key) is handled by the unique index;
- accounts are never deleted, so "account exists" can't become false mid-transaction.

### The race this design does NOT handle yet: overdrafts

There's no "balance can't go negative" rule. If you add one naively:

```
A: SELECT balance(Ada) -> 5,000     B: SELECT balance(Ada) -> 5,000
A: insert debit 5,000               B: insert debit 5,000
Ada is now at -5,000.
```

This is **write skew** (DDIA chapter 7): both transactions read the same data, then write different rows. Read Committed won't stop it. Three fixes, with tradeoffs:

| Fix | How | Tradeoff |
|---|---|---|
| Row lock | `SELECT ... FROM accounts WHERE id IN (...) ORDER BY id FOR UPDATE` before checking the balance | Simple and common. Transfers on the same account run one at a time (a hot account becomes a bottleneck). Lock in id order to avoid deadlocks. |
| Serializable isolation | `SET TRANSACTION ISOLATION LEVEL SERIALIZABLE` | Postgres detects the conflict and aborts one transaction. You **must** retry on serialization failure. Correct without thinking about locks, but more aborts under contention. |
| Stored balance + conditional update | `UPDATE accounts SET balance = balance - x WHERE id = ? AND balance >= x` | Fast, and a single statement is atomic. Brings back the stored-balance drift risk from section 3. |
## 7. How it scales (and what breaks first)

| Load | Bottleneck | Fix |
|---|---|---|
| Today | nothing | one Postgres, one app instance |
| Many requests | Jetty threads / CPU | run more app instances behind a load balancer. The app is **stateless**, so this is trivial. |
| Many app instances | Postgres connections (each instance has a Hikari pool of ~10) | size pools so total < Postgres `max_connections`, or add PgBouncer |
| Accounts with millions of entries | `SUM(...)` over every entry gets slow | **balance snapshots**: store "balance as of entry N", then sum only entries after N. Or keep a stored balance updated in the same transaction as the entries. |
| Heavy reads (dashboards, statements) | primary Postgres | **read replicas** (DDIA chapter 5). Beware replication lag: a user may not see a transfer they just made. Read the user's own balance from the primary. |
| Huge `entries` table | index size, vacuum | partition `entries` by time or by account |
| Other systems need to react to transfers | coupling | **transactional outbox**: write an `outbox` row in the same transaction, and a separate process publishes it to Kafka (DDIA chapter 11). Never publish to Kafka *inside* the transaction: the publish can succeed and the commit fail. |
| A single hot account (for example, a fees account) | row lock contention | split it into N sub-accounts and sum them, or batch postings |

**Notice what doesn't change:** double-entry, integer money, append-only entries, idempotency at the database. Those are the invariants. Scaling changes *where* the balance is computed and *how many copies* of the data exist.

## 8. Failure modes

| What happens | Result | Why it's safe |
|---|---|---|
| Server crashes mid-transfer | rollback, nothing written | atomic transaction |
| Client times out and retries | original result returned | idempotency key |
| Retry with the same key but different amounts | 422 | `same-request?` compares the bodies |
| Postgres down | `/health` returns 503, other endpoints 500 | health check pings the DB. A load balancer can route away. |
| Malformed JSON | 400 `malformed_json` | Muuntaja decode error mapped in middleware |
| Unexpected bug | 500 `internal_error`, stack trace only in logs | never leak internals to clients |

## 9. Deliberately missing (and what you'd add for production)

- **Auth:** anyone can move anyone's money. Add JWT or API keys, and check the caller owns the debited account.
- **Overdraft rule:** see section 6.
- **Pagination:** `GET /entries` returns everything. Use keyset pagination (`WHERE id > ? ORDER BY id LIMIT 50`), which the `(account_id, id)` index already supports. This is an exercise in `EXERCISES.md`.
- **Currencies:** one implicit currency. Add a `currency` column on accounts, and require all entries in a transfer to share one.
- **Observability:** structured logs, request IDs, metrics (latency, transfer count, 4xx/5xx rates).
- **Idempotency key expiry:** see section 5.

## 10. DDIA reading map

| Topic here | DDIA |
|---|---|
| Atomic transfers, Read Committed, write skew, check-then-act | Ch 7, Transactions |
| Read replicas, replication lag, read-your-writes | Ch 5, Replication |
| Partitioning `entries`, hot accounts | Ch 6, Partitioning |
| Retries, timeouts, at-least-once delivery | Ch 8, Trouble with Distributed Systems |
| Entries as an event log, derived balances, outbox, exactly-once via idempotency | Ch 11, Stream Processing; Ch 12, The Future of Data Systems |

## 11. Design questions

1. Why store money as integers? What would go wrong with `DOUBLE`?
2. Why derive the balance instead of storing it? When would you change your mind?
3. Walk me through two identical `POST /transfers` arriving at the same millisecond.
4. What happens if the server crashes after inserting the transfer row but before the entries?
5. Add a no-overdraft rule. What race appears, and how do you prevent it?
6. A merchant's fees account receives 1,000 credits a second. What breaks, and how do you fix it?
7. You need to send an email after every transfer. Where does that code go, and why not inside the transaction?
8. How would you scale balance reads to 10x traffic without serving stale balances to the account owner?
