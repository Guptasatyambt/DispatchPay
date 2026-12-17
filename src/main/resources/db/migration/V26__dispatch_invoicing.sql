-- Invoices DispatchPay issues itself: one per confirmed dispatch (source DISPATCH) or entered by hand
-- (source ISSUED), numbered <2 letters of the business name><YYMM>-<5-digit serial of the month>.
-- They are built from lines (product, quantity, price, discount %, tax %). A line without a price
-- keeps the invoice PRICE_PENDING: its header amounts stay 0, so it is owed nowhere (outstanding,
-- statement, credit check, matching) until every line is priced and it turns OPEN. Imported and
-- external invoices are always OPEN.
-- Returns inspected with a credit note REQUIRED become SALES_RETURN credit notes with lines priced
-- from the invoice (source RETURN), pending approval like every credit note.
-- Notifications are in-app messages to members (here: invoices that need prices).

ALTER TABLE invoice ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'OPEN';
-- Tax of the lines; tax and other charges entered as amounts stay in charges_amount.
ALTER TABLE invoice ADD COLUMN tax_amount BIGINT NOT NULL DEFAULT 0;

ALTER TABLE invoice DROP CONSTRAINT ck_invoice_source;
ALTER TABLE invoice ADD CONSTRAINT ck_invoice_source
    CHECK (source IN ('IMPORTED', 'EXTERNAL', 'MANUAL', 'DISPATCH', 'ISSUED'));
ALTER TABLE invoice DROP CONSTRAINT ck_invoice_amounts;
ALTER TABLE invoice ADD CONSTRAINT ck_invoice_amounts CHECK (goods_amount >= 0 AND discount_amount >= 0
    AND discount_amount <= goods_amount AND tax_amount >= 0 AND charges_amount >= 0
    AND total_amount = goods_amount - discount_amount + tax_amount + charges_amount
    AND (total_amount > 0 OR status = 'PRICE_PENDING'));
ALTER TABLE invoice ADD CONSTRAINT ck_invoice_status CHECK (status IN ('PRICE_PENDING', 'OPEN')
    AND (status = 'OPEN' OR (source IN ('DISPATCH', 'ISSUED') AND total_amount = 0 AND goods_amount = 0
                             AND discount_amount = 0 AND tax_amount = 0 AND charges_amount = 0)));

CREATE TABLE invoice_line (
    id               UUID          PRIMARY KEY,
    business_id      UUID          NOT NULL,
    invoice_id       UUID          NOT NULL,
    line_no          INTEGER       NOT NULL,
    product_id       UUID          NOT NULL,
    -- The dispatch line it bills; NULL on an invoice entered by hand.
    dispatch_line_id UUID,
    quantity         NUMERIC(19,6) NOT NULL,
    unit             VARCHAR(16)   NOT NULL,
    unit_factor      NUMERIC(19,6) NOT NULL,
    base_quantity    NUMERIC(19,6) NOT NULL,
    -- Paise per entered unit; NULL until priced.
    unit_price       BIGINT,
    discount_percent NUMERIC(5,2)  NOT NULL DEFAULT 0,
    tax_rate         NUMERIC(5,2)  NOT NULL DEFAULT 0,
    -- Computed from the price (half-up to paise); NULL while unpriced.
    amount           BIGINT,
    discount_amount  BIGINT,
    tax_amount       BIGINT,
    CONSTRAINT ck_invoice_line_quantity CHECK (quantity >= 0 AND unit_factor > 0 AND base_quantity >= 0),
    CONSTRAINT ck_invoice_line_percent CHECK (discount_percent BETWEEN 0 AND 100 AND tax_rate BETWEEN 0 AND 100),
    CONSTRAINT ck_invoice_line_price CHECK ((unit_price IS NULL) = (amount IS NULL)
        AND (amount IS NULL) = (discount_amount IS NULL) AND (amount IS NULL) = (tax_amount IS NULL)
        AND (unit_price IS NULL OR (unit_price >= 0 AND amount >= 0 AND discount_amount >= 0
                                    AND discount_amount <= amount AND tax_amount >= 0))),
    CONSTRAINT uq_invoice_line_no UNIQUE (invoice_id, line_no),
    CONSTRAINT uq_invoice_line_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_invoice_line_invoice FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_invoice_line_product FOREIGN KEY (business_id, product_id) REFERENCES product (business_id, id),
    CONSTRAINT fk_invoice_line_dispatch_line
        FOREIGN KEY (business_id, dispatch_line_id) REFERENCES dispatch_line (business_id, id)
);

-- A dispatch line is billed by at most one issued invoice.
CREATE UNIQUE INDEX uq_invoice_line_dispatch_line ON invoice_line (dispatch_line_id) WHERE dispatch_line_id IS NOT NULL;
CREATE INDEX ix_invoice_pending ON invoice (business_id, created_at DESC) WHERE status = 'PRICE_PENDING';

-- MANUAL: entered by a member; RETURN: built from an inspected return, at most once per return.
ALTER TABLE credit_note ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'MANUAL';
ALTER TABLE credit_note ADD CONSTRAINT ck_credit_note_source CHECK (source IN ('MANUAL', 'RETURN')
    AND (source = 'MANUAL' OR (return_id IS NOT NULL AND reason = 'SALES_RETURN')));
CREATE UNIQUE INDEX uq_credit_note_return_source ON credit_note (return_id) WHERE source = 'RETURN';

-- The returned goods a RETURN credit note pays back; their totals sum to credit_note.amount.
CREATE TABLE credit_note_line (
    id               UUID          PRIMARY KEY,
    business_id      UUID          NOT NULL,
    credit_note_id   UUID          NOT NULL,
    line_no          INTEGER       NOT NULL,
    invoice_line_id  UUID          NOT NULL,
    return_line_id   UUID          NOT NULL,
    -- Returned, as entered on the return.
    quantity         NUMERIC(19,6) NOT NULL,
    unit             VARCHAR(16)   NOT NULL,
    base_quantity    NUMERIC(19,6) NOT NULL,
    -- Paise per unit of price_factor base units (the invoice line's unit); the invoice line's price
    -- by default, editable until the credit note is decided.
    unit_price       BIGINT        NOT NULL,
    price_factor     NUMERIC(19,6) NOT NULL,
    discount_percent NUMERIC(5,2)  NOT NULL,
    tax_rate         NUMERIC(5,2)  NOT NULL,
    amount           BIGINT        NOT NULL,
    discount_amount  BIGINT        NOT NULL,
    tax_amount       BIGINT        NOT NULL,
    CONSTRAINT ck_credit_note_line CHECK (quantity > 0 AND base_quantity > 0 AND price_factor > 0
        AND unit_price >= 0 AND amount >= 0 AND discount_amount >= 0 AND discount_amount <= amount
        AND tax_amount >= 0),
    CONSTRAINT uq_credit_note_line_no UNIQUE (credit_note_id, line_no),
    CONSTRAINT fk_credit_note_line_note
        FOREIGN KEY (business_id, credit_note_id) REFERENCES credit_note (business_id, id),
    CONSTRAINT fk_credit_note_line_invoice_line
        FOREIGN KEY (business_id, invoice_line_id) REFERENCES invoice_line (business_id, id),
    CONSTRAINT fk_credit_note_line_return_line
        FOREIGN KEY (business_id, return_line_id) REFERENCES sales_return_line (business_id, id)
);

CREATE TABLE notification (
    id            UUID          PRIMARY KEY,
    business_id   UUID          NOT NULL,
    -- The member it is for.
    membership_id UUID          NOT NULL,
    type          VARCHAR(40)   NOT NULL,
    title         VARCHAR(200)  NOT NULL,
    body          VARCHAR(1000) NOT NULL,
    -- What it is about, e.g. ('invoice', id).
    resource_type VARCHAR(40),
    resource_id   UUID,
    created_at    TIMESTAMPTZ   NOT NULL,
    read_at       TIMESTAMPTZ,
    CONSTRAINT fk_notification_membership
        FOREIGN KEY (business_id, membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_notification_recipient ON notification (membership_id, created_at DESC, id DESC);
CREATE INDEX ix_notification_resource ON notification (resource_id) WHERE read_at IS NULL;
