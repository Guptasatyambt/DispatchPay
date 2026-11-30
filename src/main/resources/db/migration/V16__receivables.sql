-- M08: invoices and receivables.
--
-- Every money fact is its own row and outstanding amounts are always derived, never stored:
--   invoice outstanding  = total - approved credit notes against it - approved adjustments against it
--   customer balance     = sum of invoice totals - every approved credit note - every approved adjustment
-- (receipts and allocations join both sums in M09/M10). An invoice is goods - discount + charges.
-- A customer's opening balance is an OPENING_BALANCE invoice as of a date; no imported invoice may
-- be dated on or before it, so nothing is counted twice.

-- Per-business counters by series: CN (credit notes), ADJ (receivable adjustments).
CREATE TABLE receivable_number (
    business_id UUID        NOT NULL REFERENCES business (id),
    series      VARCHAR(8)  NOT NULL,
    last_number BIGINT      NOT NULL,
    PRIMARY KEY (business_id, series),
    CONSTRAINT ck_receivable_number CHECK (last_number > 0)
);

CREATE TABLE invoice (
    id                       UUID         PRIMARY KEY,
    business_id              UUID         NOT NULL REFERENCES business (id),
    customer_id              UUID         NOT NULL,
    -- INVOICE: a sales invoice of the external accounting system; OPENING_BALANCE: what the customer
    -- owed when they were added, as of invoice_date.
    kind                     VARCHAR(16)  NOT NULL,
    -- IMPORTED (invoice import), EXTERNAL (entered when linking a dispatch), MANUAL (opening balance
    -- entered with the customer), IMPORTED also for opening balances from a customer import.
    source                   VARCHAR(16)  NOT NULL,
    number                   VARCHAR(40),
    invoice_date             DATE         NOT NULL,
    due_date                 DATE         NOT NULL,
    goods_amount             BIGINT       NOT NULL,
    discount_amount          BIGINT       NOT NULL DEFAULT 0,
    charges_amount           BIGINT       NOT NULL DEFAULT 0,
    total_amount             BIGINT       NOT NULL,
    note                     VARCHAR(500),
    -- NEEDS_REVIEW once a linked dispatch is reversed; cleared explicitly with a note.
    review_status            VARCHAR(16)  NOT NULL DEFAULT 'NONE',
    review_note              VARCHAR(500),
    import_id                UUID,
    import_row               INTEGER,
    created_by_membership_id UUID         NOT NULL,
    created_at               TIMESTAMPTZ  NOT NULL,
    updated_at               TIMESTAMPTZ  NOT NULL,
    version                  BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_invoice_kind CHECK (kind IN ('INVOICE', 'OPENING_BALANCE')),
    CONSTRAINT ck_invoice_source CHECK (source IN ('IMPORTED', 'EXTERNAL', 'MANUAL')),
    CONSTRAINT ck_invoice_number CHECK ((kind = 'INVOICE') = (number IS NOT NULL)),
    CONSTRAINT ck_invoice_dates CHECK (due_date >= invoice_date),
    CONSTRAINT ck_invoice_amounts CHECK (goods_amount >= 0 AND discount_amount >= 0
        AND discount_amount <= goods_amount AND charges_amount >= 0
        AND total_amount = goods_amount - discount_amount + charges_amount AND total_amount > 0),
    CONSTRAINT ck_invoice_opening CHECK (kind = 'INVOICE' OR (discount_amount = 0 AND charges_amount = 0)),
    CONSTRAINT ck_invoice_review CHECK (review_status IN ('NONE', 'NEEDS_REVIEW')),
    CONSTRAINT ck_invoice_import CHECK ((import_id IS NULL) = (import_row IS NULL)),
    CONSTRAINT uq_invoice_tenant UNIQUE (business_id, id),
    -- An import row creates at most one invoice.
    CONSTRAINT uq_invoice_import_row UNIQUE (import_id, import_row),
    CONSTRAINT fk_invoice_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_invoice_created_by
        FOREIGN KEY (business_id, created_by_membership_id) REFERENCES business_membership (business_id, id)
);

-- Invoice numbers are unique in the business, ignoring case: the same invoice never comes in twice.
CREATE UNIQUE INDEX uq_invoice_number ON invoice (business_id, lower(number)) WHERE number IS NOT NULL;
-- One opening balance per customer.
CREATE UNIQUE INDEX uq_invoice_opening ON invoice (business_id, customer_id) WHERE kind = 'OPENING_BALANCE';
CREATE INDEX ix_invoice_customer ON invoice (business_id, customer_id, invoice_date);
CREATE INDEX ix_invoice_recent ON invoice (business_id, created_at DESC, id DESC);

-- Tax and other charges of an invoice; their sum is invoice.charges_amount.
CREATE TABLE invoice_charge (
    invoice_id  UUID        NOT NULL,
    business_id UUID        NOT NULL,
    position    INTEGER     NOT NULL,
    type        VARCHAR(8)  NOT NULL,
    label       VARCHAR(60) NOT NULL,
    amount      BIGINT      NOT NULL,
    PRIMARY KEY (invoice_id, position),
    CONSTRAINT ck_invoice_charge CHECK (type IN ('TAX', 'OTHER') AND length(btrim(label)) > 0 AND amount > 0),
    CONSTRAINT fk_invoice_charge_invoice FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id)
);

-- Which dispatches (challans) an invoice bills: many to many, each pair once.
CREATE TABLE invoice_dispatch_link (
    invoice_id              UUID         NOT NULL,
    dispatch_id             UUID         NOT NULL,
    business_id             UUID         NOT NULL,
    linked_by_membership_id UUID         NOT NULL,
    linked_at               TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (invoice_id, dispatch_id),
    CONSTRAINT fk_invoice_dispatch_link_invoice
        FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_invoice_dispatch_link_dispatch
        FOREIGN KEY (business_id, dispatch_id) REFERENCES dispatch (business_id, id),
    CONSTRAINT fk_invoice_dispatch_link_by
        FOREIGN KEY (business_id, linked_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_invoice_dispatch_link_dispatch ON invoice_dispatch_link (dispatch_id);

-- Credit notes and receivable adjustments share one approval lifecycle (maker-checker): only APPROVED
-- rows reduce what is owed. Neither is ever cash.
CREATE TABLE credit_note (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    number                    VARCHAR(16)  NOT NULL,
    customer_id               UUID         NOT NULL,
    -- NULL: on account, to be applied to invoices later (M10).
    invoice_id                UUID,
    return_id                 UUID,
    reason                    VARCHAR(24)  NOT NULL,
    amount                    BIGINT       NOT NULL,
    note_date                 DATE         NOT NULL,
    note                      VARCHAR(500),
    status                    VARCHAR(16)  NOT NULL,
    created_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    decided_by_membership_id  UUID,
    decided_at                TIMESTAMPTZ,
    decision_note             VARCHAR(500),
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_credit_note_reason CHECK (
        reason IN ('SALES_RETURN', 'PRICE_CORRECTION', 'QUALITY_CLAIM', 'SCHEME', 'OTHER')
        AND (reason <> 'OTHER' OR note IS NOT NULL)),
    CONSTRAINT ck_credit_note_amount CHECK (amount > 0),
    CONSTRAINT ck_credit_note_status CHECK (status IN ('PENDING_APPROVAL', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_credit_note_decided CHECK (
        (status = 'PENDING_APPROVAL') = (decided_by_membership_id IS NULL AND decided_at IS NULL)),
    CONSTRAINT uq_credit_note_number UNIQUE (business_id, number),
    CONSTRAINT uq_credit_note_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_credit_note_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_credit_note_invoice FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_credit_note_return FOREIGN KEY (business_id, return_id) REFERENCES sales_return (business_id, id),
    CONSTRAINT fk_credit_note_created_by
        FOREIGN KEY (business_id, created_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_credit_note_decided_by
        FOREIGN KEY (business_id, decided_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_credit_note_customer ON credit_note (business_id, customer_id, note_date);
CREATE INDEX ix_credit_note_invoice ON credit_note (invoice_id) WHERE invoice_id IS NOT NULL;

CREATE TABLE receivable_adjustment (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    number                    VARCHAR(16)  NOT NULL,
    customer_id               UUID         NOT NULL,
    invoice_id                UUID         NOT NULL,
    type                      VARCHAR(16)  NOT NULL,
    amount                    BIGINT       NOT NULL,
    adjustment_date           DATE         NOT NULL,
    note                      VARCHAR(500),
    status                    VARCHAR(16)  NOT NULL,
    created_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    decided_by_membership_id  UUID,
    decided_at                TIMESTAMPTZ,
    decision_note             VARCHAR(500),
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_receivable_adjustment_type CHECK (type IN ('TDS', 'DISCOUNT', 'WRITE_OFF', 'ROUND_OFF')),
    CONSTRAINT ck_receivable_adjustment_amount CHECK (amount > 0),
    CONSTRAINT ck_receivable_adjustment_status CHECK (status IN ('PENDING_APPROVAL', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_receivable_adjustment_decided CHECK (
        (status = 'PENDING_APPROVAL') = (decided_by_membership_id IS NULL AND decided_at IS NULL)),
    CONSTRAINT uq_receivable_adjustment_number UNIQUE (business_id, number),
    CONSTRAINT uq_receivable_adjustment_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_receivable_adjustment_customer
        FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_receivable_adjustment_invoice
        FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_receivable_adjustment_created_by
        FOREIGN KEY (business_id, created_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_receivable_adjustment_decided_by
        FOREIGN KEY (business_id, decided_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_receivable_adjustment_customer ON receivable_adjustment (business_id, customer_id, adjustment_date);
CREATE INDEX ix_receivable_adjustment_invoice ON receivable_adjustment (invoice_id);

ALTER TABLE import_job DROP CONSTRAINT ck_import_job_type;
ALTER TABLE import_job ADD CONSTRAINT ck_import_job_type
    CHECK (type IN ('PRODUCTS', 'CUSTOMERS', 'OPENING_STOCK', 'INVOICES'));
