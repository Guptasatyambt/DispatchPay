-- M09.S05/S06: cheques received from customers and their outcomes.
--
-- A cheque is an instrument, not money: while PENDING it changes nothing a customer owes. Clearing it
-- (with the bank's reference for the credit) records a CHEQUE payment that counts like any settled
-- payment and may be allocated to invoices. A cheque that comes back unpaid is RETURNED: if it had
-- cleared, its payment is reversed through payment_reversal and its allocations are reversed, all in
-- one transaction. A returned cheque may be presented again (PENDING, next presentation); each
-- clearance has its own payment, so a presentation is reversed at most once.

ALTER TABLE payment DROP CONSTRAINT ck_payment_kind;
ALTER TABLE payment ADD CONSTRAINT ck_payment_kind CHECK (kind IN ('CASH', 'CHEQUE'));

-- The bank's reference of the credit that settled a payment (cheque clearance). One credit settles
-- one payment, ever, even after that payment is reversed.
ALTER TABLE payment ADD COLUMN bank_reference VARCHAR(64);
CREATE UNIQUE INDEX uq_payment_bank_reference ON payment (business_id, upper(bank_reference))
    WHERE bank_reference IS NOT NULL;

CREATE TABLE cheque_receipt (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    -- CHQ-000001; its clearances are payments CHQ-000001, CHQ-000001/2, ...
    number                    VARCHAR(16)  NOT NULL,
    customer_id               UUID         NOT NULL,
    amount                    BIGINT       NOT NULL,
    -- As printed on the cheque. Only these bank details are kept: no account number, IFSC or image.
    cheque_number             VARCHAR(6)   NOT NULL,
    -- May be in the future (post-dated); the cheque cannot clear before it.
    cheque_date               DATE         NOT NULL,
    bank_name                 VARCHAR(100) NOT NULL,
    branch                    VARCHAR(100),
    -- The business date the cheque was handed over, and the member who took it.
    received_on               DATE         NOT NULL,
    received_by_membership_id UUID         NOT NULL,
    -- The payment claim this cheque answers, if any.
    claim_id                  UUID,
    note                      VARCHAR(500),
    status                    VARCHAR(16)  NOT NULL,
    -- 1 for the first presentation; a re-presentation adds one.
    presentation              INT          NOT NULL DEFAULT 1,
    -- The payment of the current clearance while CLEARED.
    payment_id                UUID,
    created_at                TIMESTAMPTZ  NOT NULL,
    updated_at                TIMESTAMPTZ  NOT NULL,
    version                   BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_cheque_receipt_amount CHECK (amount > 0),
    CONSTRAINT ck_cheque_receipt_number CHECK (cheque_number ~ '^[0-9]{6}$'),
    CONSTRAINT ck_cheque_receipt_status CHECK (status IN ('PENDING', 'CLEARED', 'RETURNED')),
    CONSTRAINT ck_cheque_receipt_payment CHECK ((status = 'CLEARED') = (payment_id IS NOT NULL)),
    CONSTRAINT ck_cheque_receipt_presentation CHECK (presentation >= 1),
    CONSTRAINT uq_cheque_receipt_number UNIQUE (business_id, number),
    CONSTRAINT uq_cheque_receipt_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_cheque_receipt_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id),
    CONSTRAINT fk_cheque_receipt_received_by
        FOREIGN KEY (business_id, received_by_membership_id) REFERENCES business_membership (business_id, id),
    CONSTRAINT fk_cheque_receipt_claim FOREIGN KEY (business_id, claim_id) REFERENCES payment_claim (business_id, id),
    CONSTRAINT fk_cheque_receipt_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id)
);

-- The same cheque (customer, bank, number) is recorded once.
CREATE UNIQUE INDEX uq_cheque_receipt_instrument
    ON cheque_receipt (business_id, customer_id, lower(bank_name), cheque_number);
-- A claim is answered by at most one cheque that is not returned.
CREATE UNIQUE INDEX uq_cheque_receipt_claim ON cheque_receipt (claim_id)
    WHERE claim_id IS NOT NULL AND status <> 'RETURNED';
CREATE INDEX ix_cheque_receipt_customer ON cheque_receipt (business_id, customer_id, received_on);
CREATE INDEX ix_cheque_receipt_recent ON cheque_receipt (business_id, created_at DESC, id DESC);

-- Each clearance of a cheque, oldest first: the payment it created and the bank credit's reference.
CREATE TABLE cheque_clearance (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    cheque_id                 UUID         NOT NULL,
    presentation              INT          NOT NULL,
    payment_id                UUID         NOT NULL,
    cleared_on                DATE         NOT NULL,
    bank_reference            VARCHAR(64)  NOT NULL,
    cleared_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_cheque_clearance_presentation UNIQUE (cheque_id, presentation),
    CONSTRAINT uq_cheque_clearance_payment UNIQUE (payment_id),
    CONSTRAINT fk_cheque_clearance_cheque FOREIGN KEY (business_id, cheque_id) REFERENCES cheque_receipt (business_id, id),
    CONSTRAINT fk_cheque_clearance_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id),
    CONSTRAINT fk_cheque_clearance_by
        FOREIGN KEY (business_id, cleared_by_membership_id) REFERENCES business_membership (business_id, id)
);

-- Each time a cheque came back unpaid. payment_id is the reversed payment when it had cleared.
CREATE TABLE cheque_return (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    cheque_id                 UUID         NOT NULL,
    presentation              INT          NOT NULL,
    reason                    VARCHAR(500) NOT NULL,
    returned_on               DATE         NOT NULL,
    payment_id                UUID,
    returned_by_membership_id UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_cheque_return_reason CHECK (length(btrim(reason)) > 0),
    CONSTRAINT uq_cheque_return_presentation UNIQUE (cheque_id, presentation),
    CONSTRAINT fk_cheque_return_cheque FOREIGN KEY (business_id, cheque_id) REFERENCES cheque_receipt (business_id, id),
    CONSTRAINT fk_cheque_return_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id),
    CONSTRAINT fk_cheque_return_by
        FOREIGN KEY (business_id, returned_by_membership_id) REFERENCES business_membership (business_id, id)
);
