-- M11: voice command orchestration.
--
-- A voice command is an edited ASR transcript a member submitted. A worker sends it to the private
-- extraction service (dispatchpay-ai) and turns the answer into a proposal revision: resolved tenant
-- entities, money in paise and calendar dates, plus whatever the member still has to choose or say.
-- Nothing in the business changes until the member confirms the current revision; confirming runs the
-- same application use case as the manual endpoint, once. Read-only queries are answered without a
-- confirmation. A command never undoes anything: an executed command is reversed in its own domain.

CREATE TABLE voice_command (
    id                        UUID          PRIMARY KEY,
    business_id               UUID          NOT NULL,
    membership_id             UUID          NOT NULL,
    -- The client's id for this submission: a resubmission returns the same command.
    client_operation_id       VARCHAR(64)   NOT NULL,
    -- NULL once purged (retention).
    transcript                VARCHAR(2000),
    locale                    VARCHAR(8)    NOT NULL,
    asr_version               VARCHAR(100),
    -- When the member spoke: the device's time unless missing or too far from the server's.
    captured_at               TIMESTAMPTZ   NOT NULL,
    device_captured_at        TIMESTAMPTZ,
    -- Comma-separated intents the member could perform when submitting.
    allowed_intents           VARCHAR(400)  NOT NULL,
    status                    VARCHAR(24)   NOT NULL,
    intent                    VARCHAR(32),
    current_revision          INT           NOT NULL DEFAULT 0,
    detected_intents          VARCHAR(200),
    unsupported_reason        VARCHAR(32),
    failure_code              VARCHAR(40),
    failure_message           VARCHAR(300),
    -- Extraction attempts made, and when the next may start (backoff).
    attempts                  INT           NOT NULL DEFAULT 0,
    next_attempt_at           TIMESTAMPTZ   NOT NULL,
    lease_owner               UUID,
    lease_expires_at          TIMESTAMPTZ,
    -- Until when it may still be extracted (RECEIVED) or confirmed (proposal states).
    expires_at                TIMESTAMPTZ   NOT NULL,
    executed_revision         INT,
    result_type               VARCHAR(32),
    result_id                 UUID,
    executed_at               TIMESTAMPTZ,
    ended_at                  TIMESTAMPTZ,
    purged_at                 TIMESTAMPTZ,
    created_at                TIMESTAMPTZ   NOT NULL,
    updated_at                TIMESTAMPTZ   NOT NULL,
    version                   BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT ck_voice_command_status CHECK (status IN (
        'RECEIVED', 'NEEDS_CLARIFICATION', 'READY_TO_CONFIRM', 'ANSWERED', 'NEEDS_SPLIT', 'UNSUPPORTED',
        'FAILED', 'EXECUTED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_voice_command_executed CHECK (
        (status = 'EXECUTED') = (executed_revision IS NOT NULL AND result_type IS NOT NULL AND executed_at IS NOT NULL)),
    CONSTRAINT uq_voice_command_operation UNIQUE (business_id, membership_id, client_operation_id),
    CONSTRAINT uq_voice_command_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_voice_command_membership
        FOREIGN KEY (business_id, membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_voice_command_pending ON voice_command (next_attempt_at) WHERE status = 'RECEIVED';
CREATE INDEX ix_voice_command_expiring ON voice_command (expires_at)
    WHERE status IN ('RECEIVED', 'NEEDS_CLARIFICATION', 'READY_TO_CONFIRM');
CREATE INDEX ix_voice_command_ended ON voice_command (ended_at) WHERE purged_at IS NULL AND ended_at IS NOT NULL;

-- Each proposal of a command: from an extraction or from the member's clarification. Append-only.
CREATE TABLE voice_command_revision (
    command_id                UUID          NOT NULL,
    revision                  INT           NOT NULL,
    business_id               UUID          NOT NULL,
    source                    VARCHAR(16)   NOT NULL,
    -- Spring's resolved proposal (ids, paise, dates, open items) and its sha256, which confirm must echo.
    proposal                  JSONB         NOT NULL,
    proposal_hash             VARCHAR(64)   NOT NULL,
    -- The extraction answer as received (NULL for clarifications, and once purged).
    raw_response              JSONB,
    schema_version            VARCHAR(8),
    provider                  VARCHAR(32),
    model_version             VARCHAR(100),
    prompt_version            VARCHAR(100),
    latency_ms                INT,
    created_by_membership_id  UUID,
    created_at                TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (command_id, revision),
    CONSTRAINT ck_voice_command_revision_source CHECK (source IN ('EXTRACTION', 'CLARIFICATION')),
    CONSTRAINT fk_voice_command_revision_command
        FOREIGN KEY (business_id, command_id) REFERENCES voice_command (business_id, id)
);

-- Every call to the extraction service, for tracing failures and retries.
CREATE TABLE voice_extraction_attempt (
    id                        UUID          PRIMARY KEY,
    command_id                UUID          NOT NULL REFERENCES voice_command (id),
    attempt                   INT           NOT NULL,
    outcome                   VARCHAR(16)   NOT NULL,
    http_status               INT,
    error_code                VARCHAR(40),
    retryable                 BOOLEAN,
    latency_ms                INT           NOT NULL,
    correlation_id            VARCHAR(64)   NOT NULL,
    created_at                TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_voice_extraction_attempt_outcome CHECK (outcome IN ('OK', 'ERROR'))
);

CREATE INDEX ix_voice_extraction_attempt_command ON voice_extraction_attempt (command_id, attempt);
