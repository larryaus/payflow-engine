ALTER TABLE payment_order
    ADD COLUMN rail VARCHAR(16) NOT NULL DEFAULT 'INTERNAL',
    ADD COLUMN routing_reason VARCHAR(255),
    ADD COLUMN rail_reference VARCHAR(64),
    ADD COLUMN rail_result VARCHAR(16),
    ADD COLUMN rail_result_reason VARCHAR(256),
    ADD COLUMN reconcile_note VARCHAR(512);

ALTER TABLE account ADD COLUMN held_balance BIGINT NOT NULL DEFAULT 0
    CHECK (held_balance BETWEEN 0 AND frozen_balance);

CREATE TABLE account_hold (
    id           BIGSERIAL PRIMARY KEY,
    reference_id VARCHAR(64) NOT NULL UNIQUE,
    account_id   VARCHAR(32) NOT NULL,
    amount       BIGINT NOT NULL CHECK (amount > 0 OR (amount = 0 AND status = 'RELEASED')),
    status       VARCHAR(16) NOT NULL CHECK (status IN ('HELD', 'CAPTURED', 'RELEASED')),
    captured_to  VARCHAR(32),
    version      BIGINT NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX idx_ledger_payment_entry_type ON ledger_entry(payment_id, entry_type);

CREATE TABLE payee (
    id             BIGSERIAL PRIMARY KEY,
    payee_id       VARCHAR(32) UNIQUE NOT NULL,
    payee_name     VARCHAR(64) NOT NULL,
    bank_name      VARCHAR(64) NOT NULL,
    bsb            VARCHAR(7),
    account_number VARCHAR(34) NOT NULL,
    bic            VARCHAR(11),
    country        CHAR(2) NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO payee (payee_id, payee_name, bank_name, bsb, account_number, bic, country)
VALUES
    ('PAYEE_CBA_01', 'Jane Citizen', 'Commonwealth Bank', '062-000', '12345678', NULL, 'AU'),
    ('PAYEE_WBC_01', 'Acme Pty Ltd', 'Westpac', '032-000', '87654321', NULL, 'AU'),
    ('PAYEE_CBA_CLOSED', 'Closed Account Pty Ltd', 'Commonwealth Bank', '062-001', '11110999', NULL, 'AU'),
    ('PAYEE_HSBC_HK', 'Wong Trading Ltd', 'HSBC Hong Kong', NULL, '400123456789', 'HSBCHKHH', 'HK')
ON CONFLICT DO NOTHING;

INSERT INTO account (account_id, account_name) VALUES
    ('SETTLE_NPP', 'NPP settlement (RBA FSS)'),
    ('SETTLE_BECS', 'BECS settlement'),
    ('SETTLE_RITS', 'RITS settlement (RBA ESA)'),
    ('SETTLE_SWIFT', 'SWIFT nostro')
ON CONFLICT DO NOTHING;
