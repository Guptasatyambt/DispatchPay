-- M09.S03/S04: cash receipts, their reversals, and allocations of receipts to invoices.
--
-- A payment is money that actually arrived (cash now; cheques and bank credits later). A SETTLED
-- payment lowers what its customer owes at once; an invoice's outstanding goes down only by the
-- ACTIVE allocations to it, so the rest of a receipt is unapplied (an advance):
--   invoice outstanding = total - approved credit notes - approved adjustments - active allocations
--   customer balance    = invoices - approved credit notes - approved adjustments - settled payments
-- Reversing a payment never deletes or edits history: a reversal row is linked to it and its
-- allocations are marked REVERSED in the same transaction.

CREATE TABLE payment (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    -- RCT-000001 for cash.
    number                    VARCHAR(16)  NOT NULL,
    kind                      VARCHAR(16)  NOT NULL,
    customer_id               UUID         NOT NULL,
    amount                    BIGINT       NOT NULL,
    -- The business date the money was received.
    received_on               DATE         NOT NULL,
    -- Who has the money: for cash, the member who took it and recorded it.
    received_by_membership_id UUID         NOT NULL,
    -- The payment claim this receipt answers, if any.
    claim_id                  UUID,
    note                      VARCHAR(500),
    -- SETTLED: counts toward the customer's balance; REVERSED: no longer counts.
    status                    VARCHAR(16)  NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    updated_at                TIMESTAMPTZ  NOT NULL,
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_payment_kind CHECK (kind IN ('CASH')),
    CONSTRAINT ck_payment_amount CHECK (amount > 0),
    CONSTRAINT ck_payment_status CHECK (status IN ('SETTLED', 'REVERSED')),
    CONSTRAINT uq_payment_number UNIQUE (business_id, number),
    CONSTRAINT uq_payment_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_payment_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_payment_received_by
        FOREIGN KEY (business_id, received_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_payment_claim FOREIGN KEY (business_id, claim_id) REFERENCES payment_claim (business_id, id)
);

-- A claim is answered by at most one receipt that still stands.
CREATE UNIQUE INDEX uq_payment_claim ON payment (claim_id) WHERE claim_id IS NOT NULL AND status <> 'REVERSED';
CREATE INDEX ix_payment_customer ON payment (business_id, customer_id, received_on);
CREATE INDEX ix_payment_recent ON payment (business_id, created_at DESC, id DESC);

-- At most one reversal per payment, so a repeated reversal cannot restore anything twice.
CREATE TABLE payment_reversal (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    payment_id                UUID         NOT NULL,
    reason                    VARCHAR(500) NOT NULL,
    -- The business date of the reversal; the statement shows it as a debit on this date.
    reversed_on               DATE         NOT NULL,
    reversed_by_membership_id UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_payment_reversal_reason CHECK (length(btrim(reason)) > 0),
    CONSTRAINT uq_payment_reversal_payment UNIQUE (payment_id),
    CONSTRAINT fk_payment_reversal_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id),
    CONSTRAINT fk_payment_reversal_by
        FOREIGN KEY (business_id, reversed_by_membership_id) REFERENCES business_membership (business_id, id)
);

-- Part of a payment applied to an invoice of the same customer. Only ACTIVE rows reduce the invoice.
CREATE TABLE receivable_allocation (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    payment_id                UUID         NOT NULL,
    invoice_id                UUID         NOT NULL,
    customer_id               UUID         NOT NULL,
    amount                    BIGINT       NOT NULL,
    status                    VARCHAR(16)  NOT NULL,
    created_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    reversed_by_membership_id UUID,
    reversed_at               TIMESTAMPTZ,
    reversal_reason           VARCHAR(500),
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_receivable_allocation_amount CHECK (amount > 0),
    CONSTRAINT ck_receivable_allocation_status CHECK (status IN ('ACTIVE', 'REVERSED')),
    CONSTRAINT ck_receivable_allocation_reversed CHECK (
        (status = 'REVERSED') = (reversed_by_membership_id IS NOT NULL AND reversed_at IS NOT NULL)),
    CONSTRAINT uq_receivable_allocation_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_receivable_allocation_payment
        FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id),
    CONSTRAINT fk_receivable_allocation_invoice
        FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_receivable_allocation_customer
        FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_receivable_allocation_created_by
        FOREIGN KEY (business_id, created_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_receivable_allocation_reversed_by
        FOREIGN KEY (business_id, reversed_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_receivable_allocation_invoice ON receivable_allocation (invoice_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_receivable_allocation_payment ON receivable_allocation (payment_id);

-- A claim answered by a receipt is RECEIVED; reversing that receipt makes it SUBMITTED again.
ALTER TABLE payment_claim DROP CONSTRAINT ck_payment_claim_status;
ALTER TABLE payment_claim ADD CONSTRAINT ck_payment_claim_status CHECK (status IN ('SUBMITTED', 'RECEIVED', 'WITHDRAWN'));
