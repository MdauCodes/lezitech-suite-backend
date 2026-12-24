-- V91: empties and loans for refill shops. Container types (a kind, a size and for gas a brand: each counted, lent and
-- valued on its own), a record of what moved
-- (only ever added to; counts are its sums) and the deposits customers leave. Full containers are not kept here:
-- they are the linked product's own stock.

CREATE TABLE container_types (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    kind       varchar(8)  NOT NULL CHECK (kind IN ('CYLINDER', 'BOTTLE', 'JERRYCAN')),
    size       numeric(8,2) NOT NULL CHECK (size > 0),
    unit       varchar(2)  NOT NULL CHECK (unit IN ('kg', 'L')),
    brand      varchar(40) NOT NULL DEFAULT '',
    name       varchar(80) NOT NULL,   -- made from the four above, e.g. K-Gas 6kg cylinder
    worth      numeric(14,2) NOT NULL DEFAULT 0 CHECK (worth >= 0),
    deposit    numeric(14,2) NOT NULL DEFAULT 0 CHECK (deposit >= 0),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_container_types ON container_types (tenant_id, kind, size, unit, lower(brand));

-- The link sits on the product that is sold (the size). WAIT: filled while they wait, nothing moves.
-- SWAP: a full one goes out and an empty should come in. NEW: the customer keeps the container.
ALTER TABLE items ADD COLUMN container_id uuid REFERENCES container_types(id) ON DELETE SET NULL;
ALTER TABLE items ADD COLUMN container_mode varchar(4) CHECK (container_mode IN ('WAIT', 'SWAP', 'NEW'));

-- What the till was told on each line; it takes effect when the sale closes. Empty means "not asked".
-- Empties brought, by the container actually brought (it may be another brand of the same size): [{"id":..,"qty":..}]
ALTER TABLE order_lines ADD COLUMN empties_brought jsonb;
ALTER TABLE order_lines ADD COLUMN empties_lent numeric(14,3);
ALTER TABLE order_lines ADD COLUMN empties_customer_id uuid REFERENCES customers(id) ON DELETE SET NULL;
ALTER TABLE order_lines ADD COLUMN empties_serial varchar(60);
-- A deposit typed for a lent one waits here; it is booked when the sale is paid or closed, once per line.
ALTER TABLE order_lines ADD COLUMN empties_deposit numeric(14,2);
ALTER TABLE order_lines ADD COLUMN empties_deposit_method varchar(5);
ALTER TABLE order_lines ADD COLUMN empties_deposit_ref varchar(60);

CREATE TABLE container_moves (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    container_id uuid NOT NULL REFERENCES container_types(id) ON DELETE CASCADE,
    place        varchar(8) NOT NULL CHECK (place IN ('EMPTY', 'CUSTOMER', 'NONE')),
    qty          numeric(14,3) NOT NULL,
    reason       varchar(20) NOT NULL,
    customer_id  uuid REFERENCES customers(id) ON DELETE SET NULL,
    order_id     uuid REFERENCES orders(id) ON DELETE SET NULL,
    worth        numeric(14,2),
    note         varchar(300),
    -- Counts are per place, as stock is. from_location_id: where it was lent, when it came back somewhere else.
    location_id      uuid REFERENCES locations(id) ON DELETE SET NULL,
    from_location_id uuid REFERENCES locations(id) ON DELETE SET NULL,
    serial       varchar(60),
    returned_by  varchar(120),
    user_id      uuid,
    user_name    varchar(200),
    created_at   timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX ix_container_moves_type ON container_moves (tenant_id, container_id, place);
CREATE INDEX ix_container_moves_order ON container_moves (order_id);

-- A deposit is the customer's money, never a sale: its own record, never a payment or an order line.
-- amount is positive when taken and negative when given back or kept.
CREATE TABLE container_deposits (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    container_id uuid REFERENCES container_types(id) ON DELETE SET NULL,
    customer_id  uuid REFERENCES customers(id) ON DELETE SET NULL,
    order_id     uuid REFERENCES orders(id) ON DELETE SET NULL,
    kind         varchar(5) NOT NULL CHECK (kind IN ('TAKEN', 'BACK', 'KEPT')),
    amount       numeric(14,2) NOT NULL CHECK (amount <> 0),
    method       varchar(5) NOT NULL CHECK (method IN ('CASH', 'MPESA', 'NONE')),
    reference    varchar(60),
    order_line_id    uuid REFERENCES order_lines(id) ON DELETE SET NULL,
    location_id      uuid REFERENCES locations(id) ON DELETE SET NULL,
    from_location_id uuid REFERENCES locations(id) ON DELETE SET NULL,
    serial       varchar(60),
    returned_by  varchar(120),
    reason       varchar(200),
    shift_id     uuid REFERENCES shifts(id) ON DELETE SET NULL,
    user_id      uuid,
    user_name    varchar(200),
    created_at   timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX ux_container_deposit_taken ON container_deposits (order_line_id) WHERE kind = 'TAKEN';
CREATE INDEX ix_container_deposits_shift ON container_deposits (shift_id);
CREATE INDEX ix_container_deposits_order ON container_deposits (order_id);
CREATE INDEX ix_container_deposits_customer ON container_deposits (tenant_id, customer_id);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['container_types', 'container_moves', 'container_deposits'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY tenant_fence ON %I
            USING (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid)
            WITH CHECK (tenant_id = nullif(current_setting('app.tenant', true), '')::uuid)$p$, t);
    END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE ON container_types TO suite_app;
-- Add-only. The one column that may change is the time, for a sale rung up offline and sent later.
GRANT SELECT, INSERT ON container_moves, container_deposits TO suite_app;
GRANT UPDATE (created_at) ON container_moves, container_deposits TO suite_app;
