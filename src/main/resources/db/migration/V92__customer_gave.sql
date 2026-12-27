SET LOCAL lock_timeout = '5s';
-- V92: what the customer gave and what was given back in cash, wherever staff take money.
-- payments.amount stays the sale's share, so sales, VAT, profit, balances, points and refunds do not move.
-- Empty on old rows, which print as they always did.
-- On a CASH row: given is the cash handed over, given_back the change.
-- On an MPESA row: given is what came in by M-Pesa, given_back the extra returned in cash from the drawer.
ALTER TABLE payments ADD COLUMN given numeric(14,2);
ALTER TABLE payments ADD COLUMN given_back numeric(14,2);

-- Money that never writes a payments row (a customer account, rent kept for the next bill) keeps the same pair,
-- and the till that took it.
ALTER TABLE customer_ledger ADD COLUMN given numeric(14,2);
ALTER TABLE customer_ledger ADD COLUMN given_back numeric(14,2);
ALTER TABLE customer_ledger ADD COLUMN shift_id uuid REFERENCES shifts(id) ON DELETE SET NULL;
CREATE INDEX ix_customer_ledger_shift ON customer_ledger (shift_id) WHERE shift_id IS NOT NULL;

ALTER TABLE lease_receipts ADD COLUMN given numeric(14,2);
ALTER TABLE lease_receipts ADD COLUMN given_back numeric(14,2);
ALTER TABLE lease_receipts ADD COLUMN shift_id uuid REFERENCES shifts(id) ON DELETE SET NULL;
CREATE INDEX ix_lease_receipts_shift ON lease_receipts (shift_id) WHERE shift_id IS NOT NULL;

-- Money taken at the door waits here until the rider or driver brings it in.
ALTER TABLE deliveries ADD COLUMN given numeric(14,2);
ALTER TABLE deliveries ADD COLUMN given_back numeric(14,2);
ALTER TABLE deliveries ADD COLUMN paid_how varchar(5);
ALTER TABLE delivery_stops ADD COLUMN cash_given numeric(14,2);
ALTER TABLE delivery_stops ADD COLUMN cash_given_back numeric(14,2);
