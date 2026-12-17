-- Safesettle. Money transfers that survive a crash. Money is bigint minor units everywhere:
-- no floats, no doubles, no decimal column without a scale.

CREATE TABLE accounts (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  code text NOT NULL UNIQUE,
  currency char(3) NOT NULL,
  balance_minor bigint NOT NULL DEFAULT 0,
  overdraft_minor bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT balance_floor CHECK (balance_minor >= -overdraft_minor)
);

CREATE TABLE transfers (
  id uuid PRIMARY KEY,
  from_account_id bigint NOT NULL REFERENCES accounts(id),
  to_account_id bigint NOT NULL REFERENCES accounts(id),
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  status text NOT NULL CHECK (status IN ('INITIATED','DEBITED','CREDITED','SETTLED','FAILED','REVERSED')),
  failure_code text,
  reversal_of uuid UNIQUE REFERENCES transfers(id),
  created_at timestamptz NOT NULL DEFAULT now(),
  settled_at timestamptz,
  CONSTRAINT two_different_accounts CHECK (from_account_id <> to_account_id),
  CONSTRAINT failure_has_code CHECK (status <> 'FAILED' OR failure_code IS NOT NULL),
  CONSTRAINT settled_has_time CHECK (status <> 'SETTLED' OR settled_at IS NOT NULL)
);

CREATE INDEX ix_transfers_open ON transfers (created_at)
  WHERE status NOT IN ('SETTLED','FAILED','REVERSED');

CREATE TABLE ledger_entries (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  transfer_id uuid NOT NULL REFERENCES transfers(id),
  account_id bigint NOT NULL REFERENCES accounts(id),
  direction text NOT NULL CHECK (direction IN ('DEBIT','CREDIT')),
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  balance_after bigint NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT one_leg_per_account UNIQUE (transfer_id, account_id, direction)
);

CREATE INDEX ix_ledger_account ON ledger_entries (account_id, id);
CREATE INDEX ix_ledger_transfer ON ledger_entries (transfer_id);

CREATE TABLE idempotency_keys (
  key text PRIMARY KEY,
  request_hash text NOT NULL,
  transfer_id uuid NOT NULL UNIQUE REFERENCES transfers(id),
  response_status int NOT NULL,
  response_body jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE outbox (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  transfer_id uuid NOT NULL REFERENCES transfers(id),
  event_type text NOT NULL,
  payload jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  published_at timestamptz
);

CREATE INDEX ix_outbox_unpublished ON outbox (id) WHERE published_at IS NULL;

CREATE TABLE statement_entries (
  transfer_id uuid NOT NULL,
  account_id bigint NOT NULL,
  direction text NOT NULL,
  amount_minor bigint NOT NULL,
  booked_at timestamptz NOT NULL,
  PRIMARY KEY (transfer_id, account_id)
);
