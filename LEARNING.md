# Learning guide

A walkthrough of this codebase for someone fluent in TypeScript/Node.js, Go and Java who is new to Clojure. Read it with the code open beside it, and keep a REPL running (`clojure -M:dev`) so you can try each idea as you meet it.

Suggested order: section 1 (the mental model), then the files in section 3 in the order listed, then section 4 (request flow), then the interview questions.

## 1. The mental model in five sentences

1. **Code is data in lists.** `(f a b)` is a call to `f` with `a` and `b`, the same as `f(a, b)`. The first thing in parentheses is always the function (or macro).
2. **Data is immutable.** `assoc`, `update`, `conj` return a new map or vector; the old one is unchanged. Think of every object as `Object.freeze`d, with structural sharing so copies are cheap.
3. **Use plain maps, not classes.** A request, a response, a database row, a config, a route table, a SQL query (HoneySQL) and a validation schema (Malli) are all plain maps and vectors. One set of functions (`get`, `assoc`, `merge`, `select-keys`, `map`, `filter`) works on all of them.
4. **Functions are the unit of design.** No classes, no DI container. Middleware is a function that wraps a function. Dependencies are passed as arguments.
5. **The REPL is the development loop.** You keep one JVM running and evaluate code into it, instead of restarting a process after every change.

## 2. Syntax cheat sheet (Clojure → TypeScript / Java)

| Clojure | TypeScript / Java | Where it first appears |
|---|---|---|
| `(ns ledger.db (:require [next.jdbc :as jdbc]))` | `import * as jdbc from 'next.jdbc'` | every file |
| `(def x 1)` | `const x = 1` (module level) | `store.clj` `opts` |
| `(defn f [a b] ...)` / `defn-` | `function f(a, b)` / `private` | `config.clj` |
| `(let [a 1 b 2] ...)` | `const a = 1; const b = 2;` (block scoped) | `db.clj` `migrate!` |
| `{:name "x"}` | `{ name: "x" }`. Keywords `:name` are the keys | everywhere |
| `(:name m)` | `m.name`. A keyword is also a lookup function | `store.clj` |
| `#(.getName %)` | `x => x.getName()` | `db.clj` |
| `(.method obj arg)` / `(Class/static)` | `obj.method(arg)` / `Class.static()` | `db.clj`, `config.clj` |
| `[{:keys [a b]}]` in params | `function f({ a, b })` destructuring | `domain.clj` `signed-amount` |
| `{:keys [ds] :as request}` | `function f(request) { const { ds } = request }` | `handlers.clj` `get-balance` |
| `(->> xs (map f) (filter g))` | `xs.map(f).filter(g)` | `db.clj` `migration-files` |
| `(-> m (assoc :a 1) (update :b inc))` | method chaining, value inserted as FIRST arg | `handlers.clj` `post-transfer` |
| `(some-> x f g)` | `x?.f()?.g()` | `domain.clj` `explain` |
| `(if-let [x (f)] a b)` | `const x = f(); if (x) a else b` | `domain.clj` |
| `(cond a x b y :else z)` | `if / else if / else` | `domain.clj` `transfer-problem` |
| `(case v :a 1 :b 2)` | `switch` on constants | `handlers.clj` |
| `(try ... (catch Exception e ...))` | `try/catch` | `handlers.clj` `health` |
| `(with-open [r (open)] ...)` | Java try-with-resources | `main.clj` |
| `(atom x)`, `@a`, `reset!`, `swap!` | a thread-safe `AtomicReference` | `dev/user.clj` |
| `(future ...)`, `@f` | `CompletableFuture.supplyAsync`, `.get()` | `api_test.clj` |
| `nil` | `null` / `undefined`. Only `nil` and `false` are falsy (`0` and `""` are truthy) | |
| Name ending `!` / `?` | convention: side effect / returns boolean | `migrate!`, `balanced?` |

## 3. File by file

### `deps.edn`: the project file

Equivalent to `package.json` scripts + dependencies, or a Maven `pom.xml`. `:paths` is the classpath. `:aliases` are named option sets: `clojure -M:run` means "use the `:run` alias's `:main-opts`", which is `-m ledger.main`, which calls `ledger.main/-main`. There is no build step: Clojure compiles source to JVM bytecode as it loads it.

### `resources/migrations/*.sql`: the schema

Three tables:

- `accounts`: just an id and a name. **No balance column.**
- `transfers`: groups entries; holds the `idempotency_key` with a `UNIQUE` constraint.
- `entries`: append-only rows `(account_id, direction, amount)`. `CHECK` constraints make the database itself reject a zero/negative amount or a bad direction, even if application code has a bug.

The index on `(account_id, id)` serves both queries that matter: "sum entries for account X" and "list entries for account X in order".

**Theory (DDIA ch. 3, Storage and Retrieval; ch. 11, Stream Processing):** the entries table is an event log, and a balance is derived state computed from it. Kleppmann's point that the log is the source of truth and everything else is a derived view (ch. 11, "State, Streams, and Immutability") is exactly why there is no balance column.

### `src/ledger/config.clj`: configuration as a map

First Clojure ideas: `ns`, `defn`, multi-arity functions (`db-spec` with 0 or 1 args, like Java overloading), and `merge` for defaults plus overrides (`{...defaults, ...overrides}` in TS). Config is just a map, so tests override `:dbname` with one `merge`, with no mocking framework.

### `src/ledger/db.clj`: pool and migrations

- `make-datasource` builds a HikariCP pool. In Java this is `new HikariDataSource(config)`. next.jdbc only needs a `javax.sql.DataSource`, so the pool is a drop-in.
- `migration-files` introduces `->>` (thread-last). Read it as a pipeline, top to bottom.
- `migrate!` introduces `let`, `doseq` (for-each for side effects), and **`jdbc/with-transaction`**:

```clojure
(jdbc/with-transaction [tx ds]
  (jdbc/execute! tx [...])
  (jdbc/execute! tx [...]))
```

That is `BEGIN; ...; COMMIT`, with `ROLLBACK` if anything throws. In Java you would write `conn.setAutoCommit(false); try { ...; conn.commit(); } catch (e) { conn.rollback(); throw e; }`. It is a macro, so it can wrap your code in that try/catch for you. Everything that must be in the transaction uses `tx`, not `ds`. Using `ds` inside the block by mistake would grab a different pooled connection outside the transaction, a classic bug.

Migrations are tracked in `schema_migrations`. Trade-off: this runner is 20 lines and easy to explain, but it has no lock, so two app instances starting together could race. Metabase uses Liquibase, which takes a database lock for exactly this reason.

### `src/ledger/domain.clj`: pure business rules

This is the most important file to be able to explain. Nothing here does I/O.

- **Malli schemas are data:** `[:map [:name [:string {:min 1}]]]`. Compare Zod's `z.object({ name: z.string().min(1) })`. Because it is a vector you could generate it, merge two schemas, or serve it as documentation.
- `explain` returns `nil` when valid, or humanized errors. Returning `nil`/data instead of throwing is idiomatic: the caller decides what an error means.
- `signed-amount` shows **destructuring** in the parameter list.
- `balance` and `balanced?` are the core ledger rule: a transfer is valid only if its entries net to zero; an account's balance is the net of its entries. The same function serves both.
- `missing-account-ids` takes the existing ids as an argument rather than querying for them. That is how you keep logic pure: the impure caller fetches data and passes it in. It also shows that **a set is a function** (`(#{1 2} 1)` returns `1`).
- `same-request?` compares a stored transfer to a replayed request. It normalises (selects the relevant keys, sorts) before comparing, because Clojure `=` on maps and vectors is deep value equality. No `equals()`/`hashCode()` to write.

Try at the REPL:

```clojure
(require '[ledger.domain :as d])
(d/transfer-problem {:entries [{:account_id 1 :direction "debit" :amount 5}]})
(d/balanced? [{:direction "debit" :amount 5} {:direction "credit" :amount 5}])
```

### `src/ledger/store.clj`: all SQL in one place

- Every function takes `db` as its first argument. It can be the pool or a transaction `tx`; next.jdbc treats both as "something I can run SQL on". This is how `post-transfer!` reuses `existing-account-ids` inside its transaction.
- `opts` uses `as-unqualified-lower-maps` so rows are `{:id 1}` rather than `{:accounts/id 1}`.
- Two SQL styles on purpose: plain SQL vectors `["... WHERE id = ?" id]`, and HoneySQL maps `{:select [:id] :from [:accounts] :where [:in :id ids]}` passed through `sql/format`, which returns the same kind of vector. Both become a JDBC `PreparedStatement` with bound parameters.
- `insert-transfer!` uses `INSERT ... ON CONFLICT (idempotency_key) DO NOTHING RETURNING ...`. If it returns no row, the key already existed.
- `post-transfer!` is the one function that needs a transaction. It returns an **outcome map** (`{:outcome :created ...}`) instead of throwing, and leaves HTTP status codes to the handler layer.

**What next.jdbc adds on top of raw JDBC:** you hand it a SQL vector, and it creates the `PreparedStatement`, binds parameters, iterates the `ResultSet`, turns each row into a Clojure map via a builder function, and closes everything. `execute!` returns all rows and `execute-one!` returns the first. `with-transaction` handles commit and rollback. `plan` (not used here) streams rows lazily without building maps, which matters for large results. It stays deliberately thin: no ORM, no entity classes, no lazy loading.

### `src/ledger/handlers.clj`: Ring handlers

The Ring spec in one line: **a handler is a function from a request map to a response map.** Compare Express:

```ts
app.get("/accounts/:id/balance", async (req, res) => res.status(200).json({...}))
```

```clojure
(defn get-balance [request] {:status 200 :body {...}})
```

Nothing mutates `res`; you return data. That makes handlers trivially testable: call them with a map and inspect the map you get back.

- `with-account` is a small higher-order function: "find the account or return 404, otherwise call `f` with it". In Java this might be an abstract base class or a filter; here it is a function argument.
- `post-transfer` shows `or` returning the first truthy value, a set used as a predicate (`(#{"unbalanced" "single_account"} x)`), `case` on the outcome keyword, and `->` with `assoc-in` to add a header.
- Ring lower-cases incoming header names, so `Idempotency-Key` is read as `"idempotency-key"`.

### `src/ledger/app.clj`: routes and middleware

- **Routes are data:** a vector of `[path {:get handler}]`. reitit compiles them into a fast router. Compare an Express router, but inspectable: `(reitit.core/routes router)` returns them.
- **Middleware** is `handler -> handler`. `wrap-datasource` is a complete example: it returns a new function that adds `:ds` to the request and calls the original. This is how dependencies reach handlers without globals.
- The middleware order matters (an onion). Errors thrown inside are caught by `exception-middleware`, which sits inside `format-response-middleware`, so error responses are still encoded as JSON. Muuntaja decodes the JSON body into `:body-params` with keyword keys.
- `make-handler` takes `ds` and returns a plain function, so tests use it directly with no server.

### `src/ledger/main.clj`: the entry point

- `start!` returns a **system map** `{:ds ... :server ...}`. A running system is just a value you can store in an atom (see `dev/user.clj`) and later pass to `stop!`. Libraries like Integrant and Component formalise this pattern for larger apps; Metabase has its own init sequence.
- `-main` is `public static void main`. `:join? false` makes Jetty return immediately instead of blocking.

### `dev/user.clj`: the REPL workflow

Start with `clojure -M:dev`, then:

```clojure
(start)                       ; server + pool + migrations, on :3000
(ledger.store/account-balance (:ds @system) 1)   ; query directly
;; edit handlers.clj, then:
(restart)                     ; reload code, restart server
(stop)
```

In an editor (VS Code with Calva, or IntelliJ with Cursive) you connect to the REPL and evaluate a single function after changing it, with no restart. This is the biggest day-to-day difference from Node/Go/Java and worth practising until it feels natural. Interviewers at Clojure shops often ask how you work, and "I keep a REPL open and evaluate forms as I write them" is the expected answer.

### `test/ledger/*_test.clj`: tests

- `domain_test.clj`: pure tests, no setup. Fast and exhaustive is easy here, which is the payoff of keeping logic pure.
- `api_test.clj`: end-to-end through `make-handler` against a real Postgres database.
  - `use-fixtures :once` opens a pool and migrates. `use-fixtures :each` truncates tables, like Jest `beforeAll` / `beforeEach`.
  - `binding` with `^:dynamic` vars gives each test access to the pool and handler.
  - `cond->` in `call` applies steps only when a condition holds: "add a JSON body if there is one, add headers if there are any".
  - `concurrent-retries-post-once` fires 10 identical requests from 10 threads (`future`) with the same key and asserts exactly one transfer was written. This test proves the idempotency design under concurrency, not just in sequence.

## 4. How a request flows

`POST /transfers` with `Idempotency-Key: order-1001`:

```
Jetty thread
  -> ring-jetty-adapter turns the HTTP request into a Ring request map
  -> reitit matches "/transfers" + :post  -> route data: middleware + handler
  -> parameters-middleware        query/form params -> :params
  -> format-negotiate             decides the response format (JSON)
  -> format-response              (on the way out) encodes the :body map as JSON
  -> exception-middleware         try/catch around everything below
  -> format-request               JSON body -> :body-params {:entries [...]}
  -> wrap-datasource              assoc :ds into the request
  -> handlers/post-transfer
       1. validate idempotency key length                     (pure)
       2. domain/transfer-problem: Malli shape, then balance  (pure)
          -> 400 / 422 here, before any DB work
       3. store/post-transfer!  in ONE transaction:
            SELECT id FROM accounts WHERE id IN (...)         -> unknown? 422
            INSERT INTO transfers ... ON CONFLICT DO NOTHING RETURNING ...
              row returned -> INSERT both entries -> :created
              no row       -> SELECT existing transfer + entries -> :replayed
          COMMIT
       4. :created  -> 201 + transfer
          :replayed -> same-request? yes -> 201 + original + Idempotent-Replayed: true
                                     no  -> 422 idempotency_key_reused
  <- response map flows back out through the middleware, body becomes JSON
  <- Jetty writes the HTTP response
```

**Concurrency detail worth knowing cold:** two identical requests arrive at once. Both pass validation. Both `INSERT` with the same key. Postgres lets the first insert proceed; the second **blocks on the unique index** until the first transaction commits, then `DO NOTHING` returns no row, and the second request reads the committed transfer and replays it. No application-level lock, no check-then-insert race. (DDIA ch. 7, Transactions: this avoids the "write skew / check-then-act" class of race by letting a uniqueness constraint arbitrate.)

## 5. Theory links (Designing Data-Intensive Applications)

| Idea in this code | DDIA |
|---|---|
| Transfer + entries commit or roll back together | Ch. 7, Transactions: atomicity |
| Read Committed default, unique index arbitrating concurrent inserts | Ch. 7: weak isolation levels, preventing lost updates |
| Idempotency key, safe client retries | Ch. 12, The Future of Data Systems: "the end-to-end argument" and uniquely identifying requests for exactly-once semantics |
| Entries as an append-only log, balance as derived state | Ch. 11: State, Streams, and Immutability |
| Index on `(account_id, id)` | Ch. 3: Storage and Retrieval, secondary indexes |
| Plain SQL migrations, schema evolution | Ch. 4: Encoding and Evolution |

## 6. Interview questions Metabase might ask about this code

**1. Why derive balances from entries instead of storing a balance column?**
A stored balance is a cache of the entries, and caches drift: a bug, a partial write or a manual fix can make the two disagree, and then you do not know which one is true. Deriving means there is exactly one source of truth, every balance is auditable back to the entries that produced it, and historical balances ("as of last Tuesday") are just a `WHERE created_at <= ...`. The cost is read performance: summing grows with the entry count. The usual fix keeps the entries authoritative and adds a derived cache, such as a periodic balance snapshot plus "entries since the snapshot", or a materialized view, that can always be rebuilt.

**2. How does the idempotency key work, and what happens with two concurrent retries?**
The key is stored on `transfers` with a `UNIQUE` constraint. Insert uses `ON CONFLICT (idempotency_key) DO NOTHING RETURNING`: a returned row means first time, so write the entries in the same transaction. No row means the key exists, so load and return the original transfer with the same status, plus an `Idempotent-Replayed` header. With concurrent duplicates, the second insert blocks on the unique index until the first commits, then inserts nothing, so only one transfer can exist. If the same key arrives with a different body, that is a client bug and we return 422 rather than silently returning a mismatched result. Extensions I would mention: key expiry, scoping keys per client, and storing a request hash instead of comparing entries.

**3. What does next.jdbc do on top of JDBC?**
JDBC gives you `Connection`, `PreparedStatement` and `ResultSet` with lots of manual resource handling. next.jdbc takes a vector `[sql & params]`, prepares and binds it, converts rows into Clojure maps through a pluggable builder (qualified, unqualified, or custom), closes resources, and gives you `with-transaction`. It works with anything that can produce a connection: a `DataSource`, a pool, a db-spec map or an existing connection. That is why the same store function runs on the pool or inside a transaction. `plan` gives a reducible, streaming result for large queries without materialising every row. It is intentionally not an ORM.

**4. How would you add support for a second database, say MySQL?**
Add the JDBC driver to `deps.edn` and make `:dbtype` configurable, since next.jdbc builds the JDBC URL from the db-spec. Then deal with dialect differences. HoneySQL has dialect support (`(sql/format q {:dialect :mysql})`) for quoting. `ON CONFLICT ... DO NOTHING` and `RETURNING` are Postgres-specific, so I would put dialect-specific queries behind a multimethod dispatching on the database type, which is the same pattern Metabase uses for its drivers: a multimethod per operation, a default implementation, and per-driver overrides, with `derive` for inheritance between drivers. Migrations would need per-dialect SQL, or a tool like Liquibase. Tests would run against both engines in CI.

**5. Where is the side-effect boundary, and why does it matter?**
`domain.clj` is pure: validation, balancing, the missing-account calculation and the replay comparison take data and return data. `store.clj` holds all I/O, and `handlers.clj` coordinates: validate (pure), then write (impure), then map the outcome to HTTP (pure). The benefit is that most rules are tested with no database and no mocks (`domain_test.clj`), and the integration tests only need to prove the wiring and the database guarantees. It also keeps the transaction small: validation finishes before a connection is taken from the pool.

Follow-ups to be ready for: why integer minor units instead of `DECIMAL` or floats; what isolation level this runs at and when you would need `SELECT ... FOR UPDATE` (an overdraft check, see EXERCISES.md); how you would paginate entries (keyset on `id`, not `OFFSET`); and what `ON CONFLICT` would do if the key were unique only per client.
