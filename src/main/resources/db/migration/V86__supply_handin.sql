-- V86: Busynez Supply phase 2. Returns weighed back at the store, cash counted by the office, gaps settled by the owner,
-- then the round is released (CLOSED) and the cash is recorded on the orders.

ALTER TABLE delivery_runs DROP CONSTRAINT delivery_runs_status_check;
ALTER TABLE delivery_runs ADD CONSTRAINT delivery_runs_status_check CHECK (status IN ('LOADING', 'OUT', 'BACK', 'CLOSED'));

-- Rounds that exist now keep the old behaviour (sent-back goods go into stock when the clerk confirms); new rounds weigh returns.
ALTER TABLE delivery_runs ADD COLUMN weigh_returns boolean NOT NULL DEFAULT false;
ALTER TABLE delivery_runs ALTER COLUMN weigh_returns SET DEFAULT true;
ALTER TABLE delivery_runs ADD COLUMN counted_cash numeric(14,2);
ALTER TABLE delivery_runs ADD COLUMN counted_by uuid;
ALTER TABLE delivery_runs ADD COLUMN counted_by_name varchar(120);
ALTER TABLE delivery_runs ADD COLUMN counted_at timestamptz;
ALTER TABLE delivery_runs ADD COLUMN returned_by uuid;
ALTER TABLE delivery_runs ADD COLUMN returned_by_name varchar(120);
ALTER TABLE delivery_runs ADD COLUMN returned_at timestamptz;
ALTER TABLE delivery_runs ADD COLUMN released_by uuid;
ALTER TABLE delivery_runs ADD COLUMN released_by_name varchar(120);
ALTER TABLE delivery_runs ADD COLUMN released_at timestamptz;

-- What the storekeeper weighed back, per item on the round.
ALTER TABLE delivery_run_lines ADD COLUMN qty_returned numeric(14,3);

-- Rounds that exist now have nothing to hand in: when they are back they count as finished. New rounds need the hand-in.
-- (Added with a default of false and then switched to true, so no UPDATE on a row-secured table is needed.)
ALTER TABLE delivery_runs ADD COLUMN handin_required boolean NOT NULL DEFAULT false;
ALTER TABLE delivery_runs ALTER COLUMN handin_required SET DEFAULT true;

-- How a gap (cash or goods, in KES) was settled by the owner.
CREATE TABLE delivery_settlements (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    run_id     uuid NOT NULL REFERENCES delivery_runs(id) ON DELETE CASCADE,
    what       varchar(5) NOT NULL CHECK (what IN ('CASH', 'GOODS')),
    how        varchar(8) NOT NULL CHECK (how IN ('WAGE', 'PAID_NOW', 'LET_GO')),
    amount     numeric(14,2) NOT NULL CHECK (amount > 0),
    reason     varchar(300),
    reference  varchar(60),
    method     varchar(5) CHECK (method IN ('CASH', 'MPESA')),
    debt_id    uuid,
    by_user    uuid,
    by_name    varchar(120),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_delivery_settlements_run ON delivery_settlements (run_id, created_at);

ALTER TABLE delivery_settlements ENABLE ROW LEVEL SECURITY;
ALTER TABLE delivery_settlements FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_fence ON delivery_settlements
    USING (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE, DELETE ON delivery_settlements TO suite_app;

-- Money that reaches a till without being a sale (a driver paying for missing goods). Only CASH rows count in the drawer;
-- M-Pesa rows are shown on the shift for matching. No sale, no tax, no profit figure reads this table.
CREATE TABLE shift_cash_in (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    shift_id   uuid NOT NULL REFERENCES shifts(id) ON DELETE CASCADE,
    amount     numeric(14,2) NOT NULL CHECK (amount > 0),
    method     varchar(5) NOT NULL CHECK (method IN ('CASH', 'MPESA')),
    reference  varchar(60),
    reason     varchar(300) NOT NULL,
    run_id     uuid REFERENCES delivery_runs(id) ON DELETE SET NULL,
    created_by uuid,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_shift_cash_in_shift ON shift_cash_in (shift_id, created_at);

ALTER TABLE shift_cash_in ENABLE ROW LEVEL SECURITY;
ALTER TABLE shift_cash_in FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_fence ON shift_cash_in
    USING (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE, DELETE ON shift_cash_in TO suite_app;
