# Exercises

Five extensions to build yourself, easiest first. Each one should end as its own git commit with passing tests (`clojure -M:test`). Work at the REPL: write the function, evaluate it, try it on sample data, then wire it in.

Do not look for a solution in this repo. None is included.

## 1. Add a test for an existing endpoint (easy, about 45 min)

`GET /accounts/:id/entries` is only checked for a single credit. Write a new `deftest` in `test/ledger/api_test.clj` that:

- creates three accounts and posts two transfers that touch the same account,
- asserts that the account's entries come back in `id` order with the right directions and amounts,
- asserts that an account with no entries returns `{"entries": []}` with status 200.

Also add a pure test in `domain_test.clj` for a multi-leg transfer that fails to balance.

You will practise `deftest`, `testing`, `is`, `let`, `map`, `select-keys`, and the `call` helper.

## 2. Pagination on the entries endpoint (easy to medium, about 1.5 h)

Support `GET /accounts/:id/entries?limit=50&after_id=120`.

- Use **keyset pagination** (`WHERE account_id = ? AND id > ? ORDER BY id LIMIT ?`), not `OFFSET`. Be ready to explain why: `OFFSET` scans and throws away rows, and pages shift when new rows arrive. The existing `(account_id, id)` index already serves this query.
- Validate the query params with a Malli schema in `domain.clj`: `limit` between 1 and 200, default 50, `after_id` optional and positive. Query params arrive as strings in `:query-params` (with string keys), so you need to parse them. Look at `malli.transform/string-transformer` and `m/decode`.
- Return `{"entries": [...], "next_after_id": 170}`, or `null` when there are no more.

## 3. Swap a query to HoneySQL (medium, about 1 h)

Rewrite `store/account-balance` using HoneySQL instead of a plain SQL string. You will need:

- `[:sum ...]`, `[:coalesce ...]`, `[:case ...]` expressions, and `[:cast ... :bigint]` (or `:raw` as a last resort),
- `sql/format` at the REPL to compare the generated SQL with the current string, character by character.

Then write one or two sentences in the commit message on when you would prefer plain SQL and when HoneySQL. Hint: think about queries that are built conditionally, like the pagination filter from exercise 2.

## 4. A currency field with validation (medium, about 2 h)

Accounts get a currency, and transfers may only move money between accounts of the same currency.

- New migration `003_add_currency.sql`: `ALTER TABLE accounts ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'NGN'`, plus a `CHECK` that it is three upper-case letters. Think about what the `DEFAULT` does to existing rows, and whether you would keep it.
- `POST /accounts` accepts `"currency"`. Validate it in the Malli schema with `[:enum "NGN" "USD" "GBP" "EUR" "CAD"]` or a regex `[:re #"^[A-Z]{3}$"]`, and decide which you prefer.
- `POST /transfers`: after fetching the accounts, reject with 422 `{"error":"currency_mismatch"}` if they do not all share one currency. Keep the rule pure: change `existing-account-ids` to return `{id currency}` and write a pure `domain/currency-problem` function that takes that map.
- Include `currency` in the balance response.

## 5. A reversal endpoint (harder, about 3 h)

`POST /transfers/:id/reverse` creates a new transfer whose entries are the original's with debit and credit swapped, so the net effect cancels out. The original is never modified or deleted: ledgers correct mistakes with new entries, not updates.

Requirements:

- A pure function `domain/reverse-entries` that flips directions. Test it without a database.
- A transfer can be reversed at most once. Add a nullable `reverses_transfer_id BIGINT UNIQUE REFERENCES transfers(id)` column, and let the unique constraint enforce "at most once" in the same way the idempotency key does. A second reversal attempt returns 409.
- 404 for an unknown transfer id.
- Everything in one `with-transaction`.
- A test that reverses a transfer and asserts both balances are back to zero, and a concurrency test like `concurrent-retries-post-once` that fires 5 reversals at once and asserts exactly one succeeds.

## Stretch: an overdraft rule (hard)

Reject a transfer that would take a debited account below zero. The naive version (read balance, check, insert) has a race: two concurrent transfers both read 100, both debit 80, and the account ends at -60. Fix it with `SELECT ... FROM accounts WHERE id IN (...) ORDER BY id FOR UPDATE` inside the transaction before computing balances. Explain why the `ORDER BY` matters (deadlocks), and compare this with running the transaction at `SERIALIZABLE` (next.jdbc: `(jdbc/with-transaction [tx ds {:isolation :serializable}] ...)`) plus retrying on serialization failures. This is DDIA chapter 7 in practice: lost updates, write skew, and explicit locking versus serializable isolation.
