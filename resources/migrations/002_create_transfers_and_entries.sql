-- A transfer groups the entries that must balance. The idempotency key is
-- UNIQUE, so the database itself refuses a second transfer with the same key.
-- NULL keys are allowed and never conflict (NULL <> NULL in a unique index).
CREATE TABLE transfers (
  id              BIGSERIAL PRIMARY KEY,
  idempotency_key TEXT UNIQUE,
  description     TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Entries are append-only. Amounts are integer minor units (kobo, cents),
-- never floating point. Balances are always derived by summing entries.
CREATE TABLE entries (
  id          BIGSERIAL PRIMARY KEY,
  transfer_id BIGINT      NOT NULL REFERENCES transfers (id),
  account_id  BIGINT      NOT NULL REFERENCES accounts (id),
  direction   TEXT        NOT NULL CHECK (direction IN ('debit', 'credit')),
  amount      BIGINT      NOT NULL CHECK (amount > 0),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Serves both "balance for account X" and "entries for account X, in order".
CREATE INDEX entries_account_id_id_idx ON entries (account_id, id);
CREATE INDEX entries_transfer_id_idx ON entries (transfer_id);
