SET LOCAL lock_timeout = '5s';
-- Separate read-only receipt capabilities from booking management and order tracking.
ALTER TABLE orders ADD COLUMN receipt_key uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE appointments ADD COLUMN receipt_key uuid NOT NULL DEFAULT gen_random_uuid();
CREATE UNIQUE INDEX orders_receipt_key ON orders(receipt_key);
CREATE UNIQUE INDEX appointments_receipt_key ON appointments(receipt_key);
CREATE INDEX payment_lookup_mpesa ON payments(tenant_id, upper(reference), order_id) WHERE method='MPESA';
