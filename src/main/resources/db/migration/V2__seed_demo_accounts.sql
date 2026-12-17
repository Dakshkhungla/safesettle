-- The two demo accounts the README and demo.sh use, plus the world account they are funded from.
-- Opening balances go through the ledger like every other rupee, so "stored balance equals the
-- sum of its ledger legs" is true on a freshly seeded database and the reconciler reports no drift.
DO $$
DECLARE
    world_id bigint;
    acc1_id  bigint;
    acc2_id  bigint;
    t        uuid;
BEGIN
    IF EXISTS (SELECT 1 FROM accounts WHERE code = 'ACC-1') THEN
        RETURN;
    END IF;

    INSERT INTO accounts (code, currency, balance_minor) VALUES ('ACC-1', 'INR', 0) RETURNING id INTO acc1_id;
    INSERT INTO accounts (code, currency, balance_minor) VALUES ('ACC-2', 'INR', 0) RETURNING id INTO acc2_id;
    -- The world account is the outside world: it can go negative, and it is where money enters from.
    INSERT INTO accounts (code, currency, balance_minor, overdraft_minor)
    VALUES ('WORLD', 'INR', 0, 1000000000000) RETURNING id INTO world_id;

    t := gen_random_uuid();
    INSERT INTO transfers (id, from_account_id, to_account_id, amount_minor, currency, status, settled_at)
    VALUES (t, world_id, acc1_id, 500000, 'INR', 'SETTLED', now());
    UPDATE accounts SET balance_minor = balance_minor - 500000 WHERE id = world_id;
    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
    VALUES (t, world_id, 'DEBIT', 500000, 'INR', (SELECT balance_minor FROM accounts WHERE id = world_id));
    UPDATE accounts SET balance_minor = balance_minor + 500000 WHERE id = acc1_id;
    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
    VALUES (t, acc1_id, 'CREDIT', 500000, 'INR', (SELECT balance_minor FROM accounts WHERE id = acc1_id));

    t := gen_random_uuid();
    INSERT INTO transfers (id, from_account_id, to_account_id, amount_minor, currency, status, settled_at)
    VALUES (t, world_id, acc2_id, 100000, 'INR', 'SETTLED', now());
    UPDATE accounts SET balance_minor = balance_minor - 100000 WHERE id = world_id;
    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
    VALUES (t, world_id, 'DEBIT', 100000, 'INR', (SELECT balance_minor FROM accounts WHERE id = world_id));
    UPDATE accounts SET balance_minor = balance_minor + 100000 WHERE id = acc2_id;
    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
    VALUES (t, acc2_id, 'CREDIT', 100000, 'INR', (SELECT balance_minor FROM accounts WHERE id = acc2_id));
END $$;
