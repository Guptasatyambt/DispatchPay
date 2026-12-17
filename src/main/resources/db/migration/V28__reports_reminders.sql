-- M13: report exports and SMS payment reminders.

-- An export of a report, built in the background as the member who asked for it, whose access is
-- checked again when it runs. The file lives in private storage until expires_at.
CREATE TABLE export_job (
    id                         UUID          PRIMARY KEY,
    business_id                UUID          NOT NULL,
    requested_by_membership_id UUID          NOT NULL,
    report                     VARCHAR(16)   NOT NULL,
    as_of                      DATE          NOT NULL,
    status                     VARCHAR(16)   NOT NULL,
    object_key                 VARCHAR(300),
    file_name                  VARCHAR(120),
    row_count                  INTEGER,
    error_code                 VARCHAR(40),
    error_message              VARCHAR(500),
    attempts                   INTEGER       NOT NULL DEFAULT 0,
    lease_owner                UUID,
    lease_until                TIMESTAMPTZ,
    created_at                 TIMESTAMPTZ   NOT NULL,
    started_at                 TIMESTAMPTZ,
    finished_at                TIMESTAMPTZ,
    expires_at                 TIMESTAMPTZ,
    CONSTRAINT ck_export_job_report CHECK (report IN ('SUMMARY', 'AGING', 'UNMATCHED')),
    CONSTRAINT ck_export_job_status CHECK (status IN ('QUEUED', 'RUNNING', 'READY', 'FAILED', 'EXPIRED')),
    CONSTRAINT ck_export_job_ready CHECK (status <> 'READY' OR (object_key IS NOT NULL AND expires_at IS NOT NULL)),
    CONSTRAINT fk_export_job_requested_by
        FOREIGN KEY (business_id, requested_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_export_job_queue ON export_job (created_at) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX ix_export_job_expiry ON export_job (expires_at) WHERE status = 'READY';

-- A customer's consent to SMS reminders: none until recorded; opting out stops every reminder.
ALTER TABLE customer ADD COLUMN sms_consent VARCHAR(16) NOT NULL DEFAULT 'NONE';
ALTER TABLE customer ADD COLUMN sms_consent_source VARCHAR(16);
ALTER TABLE customer ADD COLUMN sms_consent_note VARCHAR(300);
ALTER TABLE customer ADD COLUMN sms_consent_at TIMESTAMPTZ;
ALTER TABLE customer ADD COLUMN sms_consent_by_membership_id UUID;
ALTER TABLE customer ADD CONSTRAINT ck_customer_sms_consent CHECK (sms_consent IN ('NONE', 'OPTED_IN', 'OPTED_OUT')
    AND (sms_consent = 'NONE') = (sms_consent_at IS NULL)
    AND (sms_consent_source IS NULL OR sms_consent_source IN ('VERBAL', 'WRITTEN', 'APP')));

-- Quiet hours of SMS reminders, in the business's time zone; a window may span midnight.
ALTER TABLE business ADD COLUMN sms_quiet_start TIME NOT NULL DEFAULT '21:00';
ALTER TABLE business ADD COLUMN sms_quiet_end TIME NOT NULL DEFAULT '09:00';

-- Remind customers of an invoice on days relative to its due date (negative: before it).
CREATE TABLE reminder_rule (
    id                         UUID          PRIMARY KEY,
    business_id                UUID          NOT NULL,
    name                       VARCHAR(100)  NOT NULL,
    offsets                    INTEGER[]     NOT NULL,
    -- The provider's (DLT-registered) template; variables: customer, amount, invoice, dueDate, business.
    template_id                VARCHAR(64)   NOT NULL,
    -- Paise still owed on the invoice for a reminder to go out.
    min_amount                 BIGINT        NOT NULL DEFAULT 1,
    active                     BOOLEAN       NOT NULL DEFAULT TRUE,
    -- The member the reminders are sent for (the last one to save the rule); checked before each send.
    managed_by_membership_id   UUID          NOT NULL,
    created_at                 TIMESTAMPTZ   NOT NULL,
    updated_at                 TIMESTAMPTZ   NOT NULL,
    version                    BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT ck_reminder_rule_name CHECK (length(btrim(name)) > 0),
    CONSTRAINT ck_reminder_rule_offsets CHECK (cardinality(offsets) BETWEEN 1 AND 10),
    CONSTRAINT ck_reminder_rule_amount CHECK (min_amount >= 1),
    CONSTRAINT uq_reminder_rule_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_reminder_rule_managed_by
        FOREIGN KEY (business_id, managed_by_membership_id) REFERENCES business_membership (business_id, id)
);

-- One SMS of a rule for an invoice at one offset: the unique key keeps a replayed planner from ever
-- planning it twice. PLANNED/HELD/RETRYING wait for next_attempt_at; SENDING is leased to a sender.
CREATE TABLE sms_delivery (
    id                  UUID          PRIMARY KEY,
    business_id         UUID          NOT NULL,
    rule_id             UUID          NOT NULL,
    invoice_id          UUID          NOT NULL,
    customer_id         UUID          NOT NULL,
    offset_days         INTEGER       NOT NULL,
    -- The day it was planned for: the invoice's due date plus the offset.
    planned_for         DATE          NOT NULL,
    status              VARCHAR(16)   NOT NULL,
    -- Why it is HELD (QUIET_HOURS, DAILY_LIMIT) or SKIPPED (PAID, NO_CONSENT, ...).
    reason              VARCHAR(40),
    attempts            INTEGER       NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMPTZ,
    lease_owner         UUID,
    lease_until         TIMESTAMPTZ,
    phone               VARCHAR(20),
    variables           JSONB,
    provider_message_id VARCHAR(100),
    provider_status     VARCHAR(40),
    last_error          VARCHAR(500),
    sent_at             TIMESTAMPTZ,
    created_at          TIMESTAMPTZ   NOT NULL,
    updated_at          TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_sms_delivery_status CHECK (status IN ('PLANNED', 'HELD', 'SENDING', 'RETRYING', 'SENT', 'DEAD',
                                                        'SKIPPED')),
    CONSTRAINT uq_sms_delivery_key UNIQUE (rule_id, invoice_id, offset_days),
    CONSTRAINT fk_sms_delivery_rule FOREIGN KEY (business_id, rule_id) REFERENCES reminder_rule (business_id, id),
    CONSTRAINT fk_sms_delivery_invoice FOREIGN KEY (business_id, invoice_id) REFERENCES invoice (business_id, id),
    CONSTRAINT fk_sms_delivery_customer FOREIGN KEY (business_id, customer_id) REFERENCES customer (business_id, id)
);

CREATE INDEX ix_sms_delivery_due ON sms_delivery (next_attempt_at)
    WHERE status IN ('PLANNED', 'HELD', 'RETRYING', 'SENDING');
CREATE INDEX ix_sms_delivery_recent ON sms_delivery (business_id, created_at DESC, id DESC);
CREATE INDEX ix_sms_delivery_customer ON sms_delivery (customer_id, sent_at) WHERE status IN ('SENT', 'SENDING');

-- Every call to the SMS provider and what it answered.
CREATE TABLE sms_attempt (
    id                  UUID          PRIMARY KEY,
    business_id         UUID          NOT NULL,
    delivery_id         UUID          NOT NULL REFERENCES sms_delivery (id),
    attempt_no          INTEGER       NOT NULL,
    -- SENT, RETRYABLE (will be tried again unless attempts ran out) or PERMANENT.
    outcome             VARCHAR(16)   NOT NULL,
    provider_message_id VARCHAR(100),
    provider_status     VARCHAR(40),
    error               VARCHAR(500),
    attempted_at        TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_sms_attempt_outcome CHECK (outcome IN ('SENT', 'RETRYABLE', 'PERMANENT')),
    CONSTRAINT uq_sms_attempt_no UNIQUE (delivery_id, attempt_no)
);
