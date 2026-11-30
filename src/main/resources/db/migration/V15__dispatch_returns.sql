-- M07: dispatch and returns.
--
-- A dispatch moves stock only when it is confirmed: one negative DISPATCH movement per line, posted
-- in the same transaction that adds the line's quantity to its order line's dispatched quantity.
-- Confirmed history is never edited: a reversal appends positive DISPATCH_REVERSAL movements and
-- takes the quantity off the order again; a return is received first (no stock effect) and inspected
-- later, when the restocked part posts positive RETURN movements. A dispatch line can be reversed or
-- returned at most once over: reversed + returned <= dispatched.

-- How many days after confirmation a dispatch may still be reversed; NULL: no limit. Set by the owner.
ALTER TABLE business ADD COLUMN dispatch_reversal_window_days INTEGER;
ALTER TABLE business ADD CONSTRAINT ck_business_reversal_window
    CHECK (dispatch_reversal_window_days BETWEEN 0 AND 3650);

-- Per-business counters: DSP-000001... at dispatch confirmation, RET-000001... when a return is recorded.
CREATE TABLE dispatch_number (
    business_id UUID   PRIMARY KEY REFERENCES business (id),
    last_number BIGINT NOT NULL,
    CONSTRAINT ck_dispatch_number CHECK (last_number > 0)
);

CREATE TABLE sales_return_number (
    business_id UUID   PRIMARY KEY REFERENCES business (id),
    last_number BIGINT NOT NULL,
    CONSTRAINT ck_sales_return_number CHECK (last_number > 0)
);

-- --- dispatch ----------------------------------------------------------------------------------------

ALTER TABLE dispatch
    ADD COLUMN number                     VARCHAR(16),
    ADD COLUMN dispatch_date              DATE,
    ADD COLUMN vehicle_number             VARCHAR(20),
    ADD COLUMN driver_name                VARCHAR(100),
    ADD COLUMN driver_phone               VARCHAR(20),
    ADD COLUMN transport_reference        VARCHAR(100),
    ADD COLUMN confirmed_by_membership_id UUID,
    ADD COLUMN confirmed_at               TIMESTAMPTZ,
    ADD COLUMN cancel_reason              VARCHAR(24),
    ADD COLUMN cancel_note                VARCHAR(500),
    ADD COLUMN cancelled_by_membership_id UUID,
    ADD COLUMN cancelled_at               TIMESTAMPTZ;

-- REVERSED: every line was reversed in full.
ALTER TABLE dispatch DROP CONSTRAINT ck_dispatch_status;
ALTER TABLE dispatch ADD CONSTRAINT ck_dispatch_status
    CHECK (status IN ('DRAFT', 'CONFIRMED', 'REVERSED', 'CANCELLED'));
ALTER TABLE dispatch ADD CONSTRAINT ck_dispatch_confirmed CHECK (
    (status IN ('CONFIRMED', 'REVERSED')) = (number IS NOT NULL AND dispatch_date IS NOT NULL
        AND confirmed_by_membership_id IS NOT NULL AND confirmed_at IS NOT NULL));
ALTER TABLE dispatch ADD CONSTRAINT ck_dispatch_cancelled CHECK (
    (status = 'CANCELLED') = (cancel_reason IS NOT NULL AND cancelled_by_membership_id IS NOT NULL
        AND cancelled_at IS NOT NULL));
ALTER TABLE dispatch ADD CONSTRAINT ck_dispatch_cancel_reason CHECK (
    cancel_reason IN ('NOT_NEEDED', 'DUPLICATE', 'WRONG_DETAILS', 'OUT_OF_STOCK', 'OTHER')
    AND (cancel_reason <> 'OTHER' OR cancel_note IS NOT NULL));
ALTER TABLE dispatch ADD CONSTRAINT uq_dispatch_number UNIQUE (business_id, number);
ALTER TABLE dispatch ADD CONSTRAINT fk_dispatch_confirmed_by
    FOREIGN KEY (business_id, confirmed_by_membership_id) REFERENCES business_membership (business_id, id);
ALTER TABLE dispatch ADD CONSTRAINT fk_dispatch_cancelled_by
    FOREIGN KEY (business_id, cancelled_by_membership_id) REFERENCES business_membership (business_id, id);

CREATE INDEX ix_dispatch_customer ON dispatch (business_id, customer_id);

ALTER TABLE dispatch_line
    ADD COLUMN reversed_quantity NUMERIC(19,6) NOT NULL DEFAULT 0,
    ADD COLUMN returned_quantity NUMERIC(19,6) NOT NULL DEFAULT 0;
ALTER TABLE dispatch_line ADD CONSTRAINT ck_dispatch_line_unwound CHECK (
    reversed_quantity >= 0 AND returned_quantity >= 0 AND reversed_quantity + returned_quantity <= base_quantity);
ALTER TABLE dispatch_line ADD CONSTRAINT uq_dispatch_line_product UNIQUE (dispatch_id, product_id);
ALTER TABLE dispatch_line ADD CONSTRAINT uq_dispatch_line_tenant UNIQUE (business_id, id);

CREATE INDEX ix_dispatch_line_dispatch ON dispatch_line (dispatch_id, line_no);

-- --- reversals ---------------------------------------------------------------------------------------

CREATE TABLE dispatch_reversal (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    dispatch_id               UUID         NOT NULL,
    reason                    VARCHAR(24)  NOT NULL,
    note                      VARCHAR(500),
    reversed_by_membership_id UUID         NOT NULL,
    reversed_at               TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_dispatch_reversal_reason CHECK (
        reason IN ('WRONG_ENTRY', 'WRONG_CUSTOMER', 'WRONG_QUANTITY', 'NOT_DELIVERED', 'OTHER')
        AND (reason <> 'OTHER' OR note IS NOT NULL)),
    CONSTRAINT uq_dispatch_reversal_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_dispatch_reversal_dispatch FOREIGN KEY (business_id, dispatch_id) REFERENCES dispatch (business_id, id),
    CONSTRAINT fk_dispatch_reversal_by
        FOREIGN KEY (business_id, reversed_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_dispatch_reversal_dispatch ON dispatch_reversal (dispatch_id, reversed_at);

-- What a reversal took back from each line: in the dispatch line's unit (or the base unit when the
-- quantity is not a whole number of line units) and in the base unit.
CREATE TABLE dispatch_reversal_line (
    reversal_id      UUID          NOT NULL,
    business_id      UUID          NOT NULL,
    dispatch_line_id UUID          NOT NULL,
    quantity         NUMERIC(19,6) NOT NULL,
    unit             VARCHAR(16)   NOT NULL,
    base_quantity    NUMERIC(19,6) NOT NULL,
    PRIMARY KEY (reversal_id, dispatch_line_id),
    CONSTRAINT ck_dispatch_reversal_line CHECK (quantity > 0 AND base_quantity > 0),
    CONSTRAINT fk_dispatch_reversal_line_reversal
        FOREIGN KEY (business_id, reversal_id) REFERENCES dispatch_reversal (business_id, id),
    CONSTRAINT fk_dispatch_reversal_line_line
        FOREIGN KEY (business_id, dispatch_line_id) REFERENCES dispatch_line (business_id, id)
);

-- --- returns -----------------------------------------------------------------------------------------

-- RECEIVED: goods are back and counted against the dispatch, nothing restocked yet.
-- INSPECTED: each line's restocked part was posted to stock; the rest was written off with a reason.
-- The credit-note decision is only recorded here; credit notes themselves are M08.
CREATE TABLE sales_return (
    id                         UUID         PRIMARY KEY,
    business_id                UUID         NOT NULL,
    number                     VARCHAR(16)  NOT NULL,
    status                     VARCHAR(16)  NOT NULL,
    dispatch_id                UUID         NOT NULL,
    customer_id                UUID         NOT NULL,
    godown_id                  UUID         NOT NULL,
    note                       VARCHAR(500),
    credit_note_decision       VARCHAR(16)  NOT NULL,
    received_by_membership_id  UUID         NOT NULL,
    received_at                TIMESTAMPTZ  NOT NULL,
    inspection_note            VARCHAR(500),
    inspected_by_membership_id UUID,
    inspected_at               TIMESTAMPTZ,
    updated_at                 TIMESTAMPTZ  NOT NULL,
    version                    BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_sales_return_status CHECK (status IN ('RECEIVED', 'INSPECTED')),
    CONSTRAINT ck_sales_return_inspected CHECK (
        (status = 'INSPECTED') = (inspected_by_membership_id IS NOT NULL AND inspected_at IS NOT NULL)),
    CONSTRAINT ck_sales_return_credit_note CHECK (credit_note_decision IN ('PENDING', 'REQUIRED', 'NOT_REQUIRED')),
    CONSTRAINT uq_sales_return_number UNIQUE (business_id, number),
    CONSTRAINT uq_sales_return_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_sales_return_dispatch FOREIGN KEY (business_id, dispatch_id) REFERENCES dispatch (business_id, id),
    CONSTRAINT fk_sales_return_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_sales_return_godown FOREIGN KEY (business_id, godown_id) REFERENCES godown (business_id, id),
    CONSTRAINT fk_sales_return_received_by
        FOREIGN KEY (business_id, received_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_sales_return_inspected_by
        FOREIGN KEY (business_id, inspected_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_sales_return_recent ON sales_return (business_id, received_at DESC, id DESC);
CREATE INDEX ix_sales_return_dispatch ON sales_return (dispatch_id);

-- restocked_quantity (base unit) is set at inspection; whatever was not restocked has a write-off reason.
CREATE TABLE sales_return_line (
    id                 UUID          PRIMARY KEY,
    business_id        UUID          NOT NULL,
    return_id          UUID          NOT NULL,
    line_no            INTEGER       NOT NULL,
    dispatch_line_id   UUID          NOT NULL,
    product_id         UUID          NOT NULL,
    quantity           NUMERIC(19,6) NOT NULL,
    unit               VARCHAR(16)   NOT NULL,
    unit_factor        NUMERIC(19,6) NOT NULL,
    base_quantity      NUMERIC(19,6) NOT NULL,
    restocked_quantity NUMERIC(19,6),
    write_off_reason   VARCHAR(16),
    CONSTRAINT ck_sales_return_line_quantity CHECK (quantity > 0 AND unit_factor > 0 AND base_quantity > 0),
    CONSTRAINT ck_sales_return_line_restocked CHECK (
        (restocked_quantity IS NULL AND write_off_reason IS NULL)
        OR (restocked_quantity IS NOT NULL AND restocked_quantity >= 0 AND restocked_quantity <= base_quantity
            AND (restocked_quantity < base_quantity) = (write_off_reason IS NOT NULL))),
    CONSTRAINT ck_sales_return_line_reason
        CHECK (write_off_reason IN ('DAMAGED', 'EXPIRED', 'DEFECTIVE', 'WRONG_ITEM', 'OTHER')),
    CONSTRAINT uq_sales_return_line_no UNIQUE (return_id, line_no),
    CONSTRAINT uq_sales_return_line_dispatch_line UNIQUE (return_id, dispatch_line_id),
    CONSTRAINT uq_sales_return_line_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_sales_return_line_return FOREIGN KEY (business_id, return_id) REFERENCES sales_return (business_id, id),
    CONSTRAINT fk_sales_return_line_dispatch_line
        FOREIGN KEY (business_id, dispatch_line_id) REFERENCES dispatch_line (business_id, id),
    CONSTRAINT fk_sales_return_line_product FOREIGN KEY (business_id, product_id) REFERENCES product (business_id, id)
);

-- --- ledger and orders -------------------------------------------------------------------------------

ALTER TABLE stock_movement ALTER COLUMN type TYPE VARCHAR(24);
ALTER TABLE stock_movement DROP CONSTRAINT ck_stock_movement_type;
ALTER TABLE stock_movement ADD CONSTRAINT ck_stock_movement_type
    CHECK (type IN ('OPENING', 'INWARD', 'ADJUSTMENT', 'DISPATCH', 'DISPATCH_REVERSAL', 'RETURN'));
-- Adjustments are signed, dispatches take stock out, everything else brings it in.
ALTER TABLE stock_movement DROP CONSTRAINT ck_stock_movement_quantity;
ALTER TABLE stock_movement ADD CONSTRAINT ck_stock_movement_quantity CHECK (quantity <> 0 AND CASE type
    WHEN 'ADJUSTMENT' THEN TRUE
    WHEN 'DISPATCH' THEN quantity < 0
    ELSE quantity > 0 END);
ALTER TABLE stock_movement DROP CONSTRAINT ck_stock_movement_source_type;
ALTER TABLE stock_movement ADD CONSTRAINT ck_stock_movement_source_type
    CHECK (source_type IN ('STOCK_DOCUMENT', 'IMPORT', 'DISPATCH', 'DISPATCH_REVERSAL', 'SALES_RETURN'));

-- A confirmed dispatch and a reversal change what an order has fulfilled: each is a committed revision.
ALTER TABLE sales_order_revision DROP CONSTRAINT ck_sales_order_revision;
ALTER TABLE sales_order_revision ADD CONSTRAINT ck_sales_order_revision
    CHECK (revision > 0 AND change IN ('CONFIRM', 'EDIT', 'CANCEL', 'DISPATCH', 'REVERSAL'));
