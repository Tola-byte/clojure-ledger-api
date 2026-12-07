# clojure-ledger-api

A small double-entry ledger HTTP API written in Clojure, backed by PostgreSQL.

It is a learning and demo project: the same core ideas as a fintech wallet ledger (balanced entries, derived balances, idempotent transfer posting) in a few hundred lines of idiomatic Clojure. It is not production software: there is no auth, no pagination, no overdraft rule and no observability.

## Stack

| Concern | Library |
|---|---|
| HTTP server | Ring + Jetty adapter |
| Routing, middleware, JSON | reitit, Muuntaja |
| Validation | Malli |
| Database access | next.jdbc (JDBC wrapper), HoneySQL (SQL as data), HikariCP pool |
| Database | PostgreSQL 16 (Docker) |
| Tests | clojure.test, ring-mock, cognitect test-runner |
| Build | Clojure CLI with `deps.edn` |

## Project layout

```
deps.edn                      dependencies and aliases (:run :migrate :dev :test)
docker-compose.yml            PostgreSQL on localhost:5433 (+ ledger_test database)
resources/migrations/*.sql    plain SQL migrations, applied in name order
src/ledger/config.clj         env vars -> config maps
src/ledger/db.clj             connection pool + migration runner
src/ledger/domain.clj         pure rules: schemas, balancing, idempotency comparison
src/ledger/store.clj          all SQL
src/ledger/handlers.clj       Ring handlers: request map -> response map
src/ledger/app.clj            routes + middleware
src/ledger/main.clj           entry point: start/stop server, migrate command
dev/user.clj                  REPL helpers: (start) (stop) (restart)
test/ledger/domain_test.clj   pure unit tests (no database)
test/ledger/api_test.clj      end-to-end tests through the handler against Postgres
```

`LEARNING.md` walks through the code file by file. `EXERCISES.md` has extensions to build.

## Prerequisites

- Java 17+
- Clojure CLI (`clojure`). Install with `brew install clojure/tools/clojure`, or with the official installer from https://clojure.org/guides/install_clojure
- Docker (for PostgreSQL)

## Run it

```bash
docker compose up -d --wait     # PostgreSQL on localhost:5433, databases ledger + ledger_test
clojure -M:run                  # applies migrations, then serves on http://localhost:3000
```

Other commands:

```bash
clojure -M:migrate              # apply pending migrations only
clojure -M:dev                  # REPL; then (start), (restart), (stop)
docker compose down -v          # stop Postgres and delete its data
```

Configuration is by environment variable, defaults in brackets: `PORT` [3000], `DB_HOST` [localhost], `DB_PORT` [5433], `DB_NAME` [ledger], `DB_USER` [ledger], `DB_PASSWORD` [ledger], `TEST_DB_NAME` [ledger_test].

To use an existing local Postgres instead of Docker, create the two databases and point the env vars at it, for example `DB_PORT=5432 DB_USER=$USER DB_PASSWORD= clojure -M:run`.

## Run the tests

```bash
docker compose up -d --wait
clojure -M:test
```

```
Running tests in #{"test"}

Testing ledger.api-test

Testing ledger.domain-test

Ran 11 tests containing 44 assertions.
0 failures, 0 errors.
```

`domain_test.clj` needs no database. `api_test.clj` needs PostgreSQL: it runs migrations on the `ledger_test` database and truncates the tables before each test. There is no in-memory database fallback; the tests rely on Postgres features (`ON CONFLICT`, `TRUNCATE ... RESTART IDENTITY`) and testing on the real engine avoids false confidence.

## API

Amounts are integers in minor units (kobo, cents). All bodies are JSON.

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | Liveness plus a `SELECT 1` against the database |
| POST | `/accounts` | Create an account `{"name": "..."}` |
| POST | `/transfers` | Post a balanced set of entries in one transaction. Optional `Idempotency-Key` header |
| GET | `/accounts/:id/balance` | Balance derived from entries (credits minus debits) |
| GET | `/accounts/:id/entries` | All entries for the account, oldest first |

### Examples

Real output from a local run (`Date` and `Server` headers removed).

Health:

```
$ curl -i localhost:3000/health
HTTP/1.1 200 OK
Content-Type: application/json;charset=utf-8

{"status":"ok","database":"up"}
```

Create two accounts:

```
$ curl -i -X POST localhost:3000/accounts -H 'Content-Type: application/json' -d '{"name":"Alice wallet"}'
HTTP/1.1 201 Created

{"id":1,"name":"Alice wallet","created_at":"2026-12-07T10:12:46Z"}

$ curl -i -X POST localhost:3000/accounts -H 'Content-Type: application/json' -d '{"name":"Bob wallet"}'
HTTP/1.1 201 Created

{"id":2,"name":"Bob wallet","created_at":"2026-12-07T10:12:46Z"}
```

Post a transfer (debit Alice, credit Bob) with an idempotency key:

```
$ curl -i -X POST localhost:3000/transfers \
    -H 'Content-Type: application/json' \
    -H 'Idempotency-Key: order-1001' \
    -d '{"description":"Pay Bob","entries":[
          {"account_id":1,"direction":"debit","amount":2500},
          {"account_id":2,"direction":"credit","amount":2500}]}'
HTTP/1.1 201 Created

{"id":1,"idempotency_key":"order-1001","description":"Pay Bob","created_at":"2026-12-07T10:12:46Z","entries":[{"id":1,"account_id":1,"direction":"debit","amount":2500},{"id":2,"account_id":2,"direction":"credit","amount":2500}]}
```

Retry the exact same request: nothing new is written, the original result comes back with a marker header:

```
HTTP/1.1 201 Created
Idempotent-Replayed: true

{"id":1,"idempotency_key":"order-1001","description":"Pay Bob","created_at":"2026-12-07T10:12:46Z","entries":[{"id":1,"account_id":1,"direction":"debit","amount":2500},{"id":2,"account_id":2,"direction":"credit","amount":2500}]}
```

Balances and entries:

```
$ curl localhost:3000/accounts/2/balance
{"account_id":2,"name":"Bob wallet","balance":2500}

$ curl localhost:3000/accounts/1/balance
{"account_id":1,"name":"Alice wallet","balance":-2500}

$ curl localhost:3000/accounts/2/entries
{"account_id":2,"entries":[{"id":2,"transfer_id":1,"account_id":2,"direction":"credit","amount":2500,"created_at":"2026-12-07T10:12:46Z"}]}
```

Errors:

| Case | Status | Body |
|---|---|---|
| Debits do not equal credits | 422 | `{"error":"unbalanced","message":"total debits must equal total credits"}` |
| Account does not exist | 422 | `{"error":"unknown_accounts","account_ids":[99]}` |
| Same idempotency key, different body | 422 | `{"error":"idempotency_key_reused","message":"this key was already used with a different request"}` |
| Fails the schema | 400 | `{"error":"invalid_request","details":{"entries":["should have at least 2 elements"]}}` |
| Body is not valid JSON | 400 | `{"error":"malformed_json"}` |
| Unknown account on GET | 404 | `{"error":"account_not_found"}` |
| Unknown route | 404 | `{"error":"not_found"}` |

A rejected transfer writes nothing: validation happens before the transaction, and the account check and inserts share one transaction.
