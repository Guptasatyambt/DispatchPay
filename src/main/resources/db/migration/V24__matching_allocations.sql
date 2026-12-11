-- M10: matching and allocation.
--
-- An allocation applies part of a settled payment, or of an approved credit note on account, to an
-- open invoice of the same customer. Allocations move value between the customer's open items only:
-- the customer's balance never changes, an invoice's outstanding goes down by its ACTIVE allocations,
-- and whatever a payment or credit note has not allocated is its unapplied (advance) amount:
--   amount = active allocations + unapplied
-- An allocation is never edited or deleted; reversing one marks it REVERSED once, with a reason.

ALTER TABLE receivable_allocation ALTER COLUMN payment_id DROP NOT NULL;
ALTER TABLE receivable_allocation ADD COLUMN credit_note_id UUID;
ALTER TABLE receivable_allocation ADD CONSTRAINT fk_receivable_allocation_credit_note
    FOREIGN KEY (business_id, credit_note_id) REFERENCES credit_note (business_id, id);
ALTER TABLE receivable_allocation ADD CONSTRAINT ck_receivable_allocation_from CHECK (
    (payment_id IS NULL) <> (credit_note_id IS NULL));

-- How it was made: with the receipt (cash receipt, cheque clearance, bank credit assignment), by hand,
-- or by approving a matching candidate.
ALTER TABLE receivable_allocation ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'RECEIPT';
ALTER TABLE receivable_allocation ALTER COLUMN source DROP DEFAULT;
ALTER TABLE receivable_allocation ADD CONSTRAINT ck_receivable_allocation_source CHECK (
    source IN ('RECEIPT', 'MANUAL', 'MATCHING'));

-- The business date the value was applied (aging), and the business date of its reversal.
ALTER TABLE receivable_allocation ADD COLUMN allocated_on DATE;
UPDATE receivable_allocation l SET allocated_on = p.received_on FROM payment p WHERE p.id = l.payment_id;
ALTER TABLE receivable_allocation ALTER COLUMN allocated_on SET NOT NULL;
ALTER TABLE receivable_allocation ADD COLUMN reversed_on DATE;
UPDATE receivable_allocation l
SET reversed_on = COALESCE((SELECT r.reversed_on FROM payment_reversal r WHERE r.payment_id = l.payment_id),
                           (l.reversed_at AT TIME ZONE 'UTC')::date)
WHERE l.status = 'REVERSED';
ALTER TABLE receivable_allocation DROP CONSTRAINT ck_receivable_allocation_reversed;
ALTER TABLE receivable_allocation ADD CONSTRAINT ck_receivable_allocation_reversed CHECK (
    (status = 'REVERSED') = (reversed_by_membership_id IS NOT NULL AND reversed_at IS NOT NULL
                             AND reversed_on IS NOT NULL));

ALTER TABLE receivable_allocation ADD COLUMN note VARCHAR(500);

CREATE INDEX ix_receivable_allocation_credit_note ON receivable_allocation (credit_note_id)
    WHERE credit_note_id IS NOT NULL;
CREATE INDEX ix_receivable_allocation_customer ON receivable_allocation (business_id, customer_id, created_at DESC);

-- A reviewer's decision on a matching candidate: append-only, so rejected candidates stay traceable.
-- An approval created the allocation named here in the same transaction; a decision alone never
-- changes a balance.
CREATE TABLE matching_decision (
    id                        UUID         PRIMARY KEY,
    business_id               UUID         NOT NULL,
    -- The money record reviewed (cash receipt, cheque or bank credit id, as /v1/payments/{id}).
    record_id                 UUID         NOT NULL,
    -- The payment the record settled when the decision was made.
    payment_id                UUID         NOT NULL,
    invoice_id                UUID         NOT NULL,
    decision                  VARCHAR(16)  NOT NULL,
    -- The candidate rules that proposed the invoice, their strongest strength, and the rules' version.
    rule_ids                  VARCHAR(200) NOT NULL,
    strength                  VARCHAR(8)   NOT NULL,
    rules_version             VARCHAR(32)  NOT NULL,
    reason                    VARCHAR(500),
    -- APPROVED: the amount allocated and the allocation made.
    amount                    BIGINT,
    allocation_id             UUID,
    decided_by_membership_id  UUID         NOT NULL,
    created_at                TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_matching_decision_decision CHECK (decision IN ('APPROVED', 'REJECTED')),
    CONSTRAINT ck_matching_decision_strength CHECK (strength IN ('STRONG', 'WEAK')),
    CONSTRAINT ck_matching_decision_shape CHECK (
        (decision = 'APPROVED' AND amount > 0 AND allocation_id IS NOT NULL)
        OR (decision = 'REJECTED' AND amount IS NULL AND allocation_id IS NULL AND reason IS NOT NULL)),
    CONSTRAINT uq_matching_decision_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_matching_decision_payment FOREIGN KEY (business_id, payment_id) REFERENCES payment (business_id, id),
    CONSTRAINT fk_matching_decision_invoice FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_matching_decision_allocation
        FOREIGN KEY (business_id, allocation_id) REFERENCES receivable_allocation (business_id, id),
    CONSTRAINT fk_matching_decision_by
        FOREIGN KEY (business_id, decided_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_matching_decision_record ON matching_decision (business_id, record_id, created_at);
CREATE INDEX ix_matching_decision_payment ON matching_decision (payment_id, invoice_id, created_at DESC);
CREATE UNIQUE INDEX uq_matching_decision_allocation ON matching_decision (allocation_id)
    WHERE allocation_id IS NOT NULL;
