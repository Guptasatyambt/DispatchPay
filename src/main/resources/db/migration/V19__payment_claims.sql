-- M09: payment evidence. A payment claim is what someone says was paid ("paid 5,000 by UPI, UTR ...").
-- It is evidence only: it never reduces what a customer owes, whatever the method. Cash receipts,
-- cleared cheques and verified bank credits are separate facts (later M09 steps), and only an
-- allocation of one of those (M10) settles an invoice.

-- Per-business counters by series: PC (payment claims).
CREATE TABLE payment_number (
    business_id UUID        NOT NULL REFERENCES business (id),
    series      VARCHAR(8)  NOT NULL,
    last_number BIGINT      NOT NULL,
    PRIMARY KEY (business_id, series),
    CONSTRAINT ck_payment_number CHECK (last_number > 0)
);

CREATE TABLE payment_claim (
    id                         UUID         PRIMARY KEY,
    business_id                UUID         NOT NULL,
    number                     VARCHAR(16)  NOT NULL,
    customer_id                UUID         NOT NULL,
    method                     VARCHAR(16)  NOT NULL,
    -- Paise claimed as paid.
    amount                     BIGINT       NOT NULL,
    -- The business date the payer says they paid on.
    paid_on                    DATE         NOT NULL,
    -- UTR, transaction id or cheque number, as given.
    reference                  VARCHAR(64),
    note                       VARCHAR(500),
    status                     VARCHAR(16)  NOT NULL,
    submitted_by_membership_id UUID         NOT NULL,
    created_at                 TIMESTAMPTZ  NOT NULL,
    withdrawn_by_membership_id UUID,
    withdrawn_at               TIMESTAMPTZ,
    withdrawal_note            VARCHAR(500),
    updated_at                 TIMESTAMPTZ  NOT NULL,
    version                    BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_payment_claim_method CHECK (method IN ('UPI', 'BANK_TRANSFER', 'CHEQUE', 'CASH', 'OTHER')),
    CONSTRAINT ck_payment_claim_amount CHECK (amount > 0),
    CONSTRAINT ck_payment_claim_reference CHECK (
        reference IS NULL OR length(btrim(reference)) > 0),
    CONSTRAINT ck_payment_claim_reference_required CHECK (
        method NOT IN ('UPI', 'BANK_TRANSFER', 'CHEQUE') OR reference IS NOT NULL),
    CONSTRAINT ck_payment_claim_status CHECK (status IN ('SUBMITTED', 'WITHDRAWN')),
    CONSTRAINT ck_payment_claim_withdrawn CHECK (
        (status = 'WITHDRAWN') = (withdrawn_by_membership_id IS NOT NULL AND withdrawn_at IS NOT NULL)),
    CONSTRAINT uq_payment_claim_number UNIQUE (business_id, number),
    CONSTRAINT uq_payment_claim_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_payment_claim_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_payment_claim_submitted_by
        FOREIGN KEY (business_id, submitted_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_payment_claim_withdrawn_by
        FOREIGN KEY (business_id, withdrawn_by_membership_id) REFERENCES business_membership (business_id, id)
);

-- A reference is claimed once per method in a business, ignoring case, until that claim is withdrawn.
CREATE UNIQUE INDEX uq_payment_claim_reference ON payment_claim (business_id, method, lower(reference))
    WHERE reference IS NOT NULL AND status <> 'WITHDRAWN';
CREATE INDEX ix_payment_claim_customer ON payment_claim (business_id, customer_id, paid_on);
CREATE INDEX ix_payment_claim_recent ON payment_claim (business_id, created_at DESC, id DESC);

-- The invoices a claim says it pays: hints for matching (M10), never a settlement. Each invoice once.
CREATE TABLE payment_claim_invoice (
    claim_id    UUID     NOT NULL,
    business_id UUID     NOT NULL,
    position    INTEGER  NOT NULL,
    invoice_id  UUID     NOT NULL,
    -- Paise of the claim meant for this invoice, when the payer said.
    amount      BIGINT,
    PRIMARY KEY (claim_id, position),
    CONSTRAINT ck_payment_claim_invoice_amount CHECK (amount IS NULL OR amount > 0),
    CONSTRAINT uq_payment_claim_invoice UNIQUE (claim_id, invoice_id),
    CONSTRAINT fk_payment_claim_invoice_claim
        FOREIGN KEY (business_id, claim_id) REFERENCES payment_claim (business_id, id),
    CONSTRAINT fk_payment_claim_invoice_invoice
        FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id)
);

CREATE INDEX ix_payment_claim_invoice_invoice ON payment_claim_invoice (invoice_id);
