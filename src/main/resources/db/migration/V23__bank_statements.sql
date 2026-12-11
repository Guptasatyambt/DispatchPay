-- M09.S08: bank statements imported into the business's own bank accounts, and the verified bank
-- credits they contain.
--
-- A statement line is a fact the bank reported: a credit or a debit on one account. Its reference is
-- unique per account and direction, so importing overlapping statements again adds nothing. A credit
-- line becomes a bank credit: verified money that arrived, but of no customer until a member assigns
-- it. Assigning records a BANK_CREDIT payment (it lowers that customer's balance); unassigning reverses
-- that payment. A credit whose reference matches a cleared cheque is LINKED to the cheque's payment
-- instead, so one bank credit never settles two payments. A credit that may repeat one already
-- imported (no reference and the same date, amount and description, or its reference on another
-- account) waits in NEEDS_REVIEW until confirmed or marked DUPLICATE.

CREATE TABLE bank_account (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    name                      VARCHAR(60)  NOT NULL,
    bank_name                 VARCHAR(100) NOT NULL,
    -- Only the last four digits of the account number are kept.
    account_last4             VARCHAR(4)   NOT NULL,
    -- An archived account takes no new imports; its lines and credits stay.
    archived                  BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    updated_at                TIMESTAMPTZ  NOT NULL,
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_bank_account_last4 CHECK (account_last4 ~ '^[0-9]{4}$'),
    CONSTRAINT uq_bank_account_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_bank_account_created_by
        FOREIGN KEY (business_id, created_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE UNIQUE INDEX uq_bank_account_name ON bank_account (business_id, lower(name));

-- A statement import names the account it is for.
ALTER TABLE import_job ADD COLUMN bank_account_id UUID;
ALTER TABLE import_job ADD CONSTRAINT fk_import_job_bank_account
    FOREIGN KEY (business_id, bank_account_id) REFERENCES bank_account (business_id, id);
ALTER TABLE import_job DROP CONSTRAINT ck_import_job_type;
ALTER TABLE import_job ADD CONSTRAINT ck_import_job_type
    CHECK (type IN ('PRODUCTS', 'CUSTOMERS', 'OPENING_STOCK', 'INVOICES', 'BANK_STATEMENT'));
ALTER TABLE import_job ADD CONSTRAINT ck_import_job_bank_account
    CHECK ((type = 'BANK_STATEMENT') = (bank_account_id IS NOT NULL));

CREATE TABLE bank_statement_line (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    bank_account_id           UUID         NOT NULL,
    import_id                 UUID         NOT NULL,
    row_number                INT          NOT NULL,
    txn_date                  DATE         NOT NULL,
    value_date                DATE,
    description               VARCHAR(500) NOT NULL,
    -- The bank's transaction id / UTR / cheque number, as given.
    reference                 VARCHAR(64),
    direction                 VARCHAR(8)   NOT NULL,
    amount                    BIGINT       NOT NULL,
    -- The account balance after this line, when the statement gives it; may be negative.
    balance                   BIGINT,
    -- sha256 of date, direction, amount and normalized description: finds repeats of lines without a reference.
    fingerprint               VARCHAR(64)  NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_bank_statement_line_direction CHECK (direction IN ('CREDIT', 'DEBIT')),
    CONSTRAINT ck_bank_statement_line_amount CHECK (amount > 0),
    CONSTRAINT uq_bank_statement_line_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_bank_statement_line_account
        FOREIGN KEY (business_id, bank_account_id) REFERENCES bank_account (business_id, id),
    CONSTRAINT fk_bank_statement_line_import FOREIGN KEY (business_id, import_id) REFERENCES import_job (business_id, id)
);

CREATE UNIQUE INDEX uq_bank_statement_line_reference
    ON bank_statement_line (bank_account_id, direction, upper(reference)) WHERE reference IS NOT NULL;
CREATE INDEX ix_bank_statement_line_fingerprint ON bank_statement_line (bank_account_id, fingerprint);
CREATE INDEX ix_bank_statement_line_import ON bank_statement_line (import_id);

CREATE TABLE bank_credit (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    -- BC-000001; its assignments are payments BC-000001, BC-000001/2, ...
    number                    VARCHAR(16)  NOT NULL,
    bank_account_id           UUID         NOT NULL,
    statement_line_id         UUID         NOT NULL,
    amount                    BIGINT       NOT NULL,
    txn_date                  DATE         NOT NULL,
    reference                 VARCHAR(64),
    description               VARCHAR(500) NOT NULL,
    status                    VARCHAR(16)  NOT NULL,
    -- Why it needs review: the line it may repeat.
    review_reason             VARCHAR(300),
    -- The credit it repeats, when marked DUPLICATE (optional).
    duplicate_of_id           UUID,
    reviewed_by_membership_id UUID,
    reviewed_at               TIMESTAMPTZ,
    review_note               VARCHAR(500),
    -- While ASSIGNED: the customer; while ASSIGNED or LINKED: the payment it settled.
    customer_id               UUID,
    payment_id                UUID,
    -- How many times it was assigned; numbers the next assignment's payment.
    assignments               INT          NOT NULL DEFAULT 0,
    created_at                TIMESTAMPTZ  NOT NULL,
    updated_at                TIMESTAMPTZ  NOT NULL,
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_bank_credit_amount CHECK (amount > 0),
    CONSTRAINT ck_bank_credit_status
        CHECK (status IN ('NEEDS_REVIEW', 'UNASSIGNED', 'ASSIGNED', 'LINKED', 'DUPLICATE')),
    CONSTRAINT ck_bank_credit_payment CHECK ((status IN ('ASSIGNED', 'LINKED')) = (payment_id IS NOT NULL)),
    CONSTRAINT ck_bank_credit_customer CHECK ((status = 'ASSIGNED') = (customer_id IS NOT NULL)),
    CONSTRAINT uq_bank_credit_number UNIQUE (business_id, number),
    CONSTRAINT uq_bank_credit_line UNIQUE (statement_line_id),
    CONSTRAINT uq_bank_credit_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_bank_credit_account FOREIGN KEY (business_id, bank_account_id) REFERENCES bank_account (business_id, id),
    CONSTRAINT fk_bank_credit_line
        FOREIGN KEY (business_id, statement_line_id) REFERENCES bank_statement_line (business_id, id),
    CONSTRAINT fk_bank_credit_duplicate_of FOREIGN KEY (business_id, duplicate_of_id) REFERENCES bank_credit (business_id, id),
    CONSTRAINT fk_bank_credit_reviewed_by
        FOREIGN KEY (business_id, reviewed_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_bank_credit_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_bank_credit_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id)
);

CREATE INDEX ix_bank_credit_recent ON bank_credit (business_id, created_at DESC, id DESC);
CREATE INDEX ix_bank_credit_reference ON bank_credit (business_id, upper(reference)) WHERE reference IS NOT NULL;

-- A payment settled by a bank credit: an assignment (BANK_CREDIT) or a cleared cheque it is linked to.
-- One credit settles at most one payment that still stands.
ALTER TABLE payment DROP CONSTRAINT ck_payment_kind;
ALTER TABLE payment ADD CONSTRAINT ck_payment_kind CHECK (kind IN ('CASH', 'CHEQUE', 'BANK_CREDIT'));
ALTER TABLE payment ADD COLUMN bank_credit_id UUID;
ALTER TABLE payment ADD CONSTRAINT fk_payment_bank_credit
    FOREIGN KEY (business_id, bank_credit_id) REFERENCES bank_credit (business_id, id);
CREATE UNIQUE INDEX uq_payment_bank_credit ON payment (bank_credit_id)
    WHERE bank_credit_id IS NOT NULL AND status <> 'REVERSED';
