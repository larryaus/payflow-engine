ALTER TABLE payment_order ALTER COLUMN currency SET DEFAULT 'AUD';
ALTER TABLE account ALTER COLUMN currency SET DEFAULT 'AUD';
ALTER TABLE ledger_entry ALTER COLUMN currency SET DEFAULT 'AUD';

UPDATE account SET currency = 'AUD';
UPDATE account AS a SET available_balance = seed.balance
FROM (VALUES
    ('acc001', 100000000), ('acc002', 5000000),
    ('acc003', 7500000), ('acc004', 2500000)
) AS seed(account_id, balance)
WHERE a.account_id = seed.account_id;
