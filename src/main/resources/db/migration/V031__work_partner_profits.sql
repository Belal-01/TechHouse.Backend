ALTER TABLE partners DROP CONSTRAINT chk_partner_kind;
ALTER TABLE partners ADD CONSTRAINT chk_partner_kind CHECK (kind IN ('OWNER', 'INVESTOR', 'WORK'));
CREATE UNIQUE INDEX uq_work_partner_per_store ON partners (store_id) WHERE kind = 'WORK';

CREATE TABLE work_partner_rates (
    partner_id UUID NOT NULL REFERENCES partners(id),
    effective_on DATE NOT NULL,
    percent NUMERIC(5,2) NOT NULL CHECK (percent BETWEEN 0 AND 100),
    PRIMARY KEY (partner_id, effective_on)
);

CREATE TABLE work_partner_approvals (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    partner_id UUID NOT NULL REFERENCES partners(id),
    from_date DATE NOT NULL,
    through_date DATE NOT NULL CHECK (through_date >= from_date),
    percent NUMERIC(5,2) NOT NULL CHECK (percent BETWEEN 0 AND 100),
    net_usd NUMERIC(19,4) NOT NULL,
    investor_usd NUMERIC(19,4) NOT NULL,
    adjustment_usd NUMERIC(19,4) NOT NULL,
    loss_in_usd NUMERIC(19,4) NOT NULL CHECK (loss_in_usd >= 0),
    loss_out_usd NUMERIC(19,4) NOT NULL CHECK (loss_out_usd >= 0),
    share_usd NUMERIC(19,4) NOT NULL CHECK (share_usd >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by UUID REFERENCES users(id),
    UNIQUE (partner_id, through_date)
);

CREATE TABLE work_partner_payments (
    id UUID PRIMARY KEY,
    partner_id UUID NOT NULL REFERENCES partners(id),
    kind VARCHAR(20) NOT NULL CHECK (kind IN ('WITHDRAWAL', 'ADVANCE_OFFSET')),
    paid_on DATE NOT NULL,
    amount NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency IN ('USD', 'SYP')),
    rate NUMERIC(19,4) CHECK (rate > 0),
    usd NUMERIC(19,4) NOT NULL CHECK (usd > 0),
    account_id UUID REFERENCES cash_accounts(id),
    note VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by UUID REFERENCES users(id),
    CHECK ((kind = 'WITHDRAWAL') = (account_id IS NOT NULL)),
    CHECK ((currency = 'SYP') = (rate IS NOT NULL))
);
CREATE INDEX idx_work_partner_payments_partner ON work_partner_payments (partner_id);

ALTER TABLE advance_entries DROP CONSTRAINT chk_advance_kind;
ALTER TABLE advance_entries ADD CONSTRAINT chk_advance_kind
    CHECK (kind IN ('WITHDRAWAL', 'RETURN', 'EXPENSE', 'PROFIT_OFFSET'));

ALTER TABLE cash_movements DROP CONSTRAINT chk_movement_type;
ALTER TABLE cash_movements ADD CONSTRAINT chk_movement_type CHECK (movement_type IN (
    'CAPITAL_IN', 'SALE_PAYMENT', 'EXCHANGE_IN', 'TRANSFER_IN', 'ADVANCE_RETURN',
    'REFUND', 'PURCHASE_PAYMENT', 'EXPENSE', 'WITHDRAWAL_PERSONAL', 'EXCHANGE_OUT', 'TRANSFER_OUT', 'ADVANCE_OUT',
    'ADJUSTMENT', 'CAPITAL_PAYOUT', 'PROFIT_PAYOUT',
    'INSTALLATION_MATERIAL_PURCHASE', 'INSTALLATION_RECEIPT', 'INSTALLATION_TECHNICIAN', 'WORK_PROFIT_PAYOUT'
));
