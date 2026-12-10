-- M09.S02: proof files (screenshots, bank PDFs) attached to a payment claim. Like the claim, a proof
-- is evidence only. Files live in private object storage; the client uploads through a pre-signed URL
-- and then asks for the upload to be checked. Only AVAILABLE proofs can be downloaded.
CREATE TABLE payment_proof (
    id                        UUID          PRIMARY KEY,
    business_id               UUID          NOT NULL,
    claim_id                  UUID          NOT NULL,
    -- AWAITING_UPLOAD: URL issued; PENDING_SCAN: checked, waiting for an asynchronous scanner;
    -- AVAILABLE: passed every check; REJECTED: failed one (object deleted);
    -- EXPIRED: never completed and purged.
    status                    VARCHAR(16)   NOT NULL,
    file_name                 VARCHAR(255)  NOT NULL,
    content_type              VARCHAR(32)   NOT NULL,
    declared_size             BIGINT        NOT NULL,
    object_key                VARCHAR(512)  NOT NULL,
    upload_expires_at         TIMESTAMPTZ   NOT NULL,
    -- Measured from the stored object when the upload is completed.
    file_size                 BIGINT,
    file_sha256               VARCHAR(64),
    -- Which scanner passed or failed it ('none' for the pass-through scanner).
    scanned_by                VARCHAR(32),
    rejection_reason          VARCHAR(200),
    uploaded_by_membership_id UUID          NOT NULL,
    created_at                TIMESTAMPTZ   NOT NULL,
    completed_at              TIMESTAMPTZ,
    updated_at                TIMESTAMPTZ   NOT NULL,
    version                   BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT ck_payment_proof_status CHECK (
        status IN ('AWAITING_UPLOAD', 'PENDING_SCAN', 'AVAILABLE', 'REJECTED', 'EXPIRED')),
    CONSTRAINT ck_payment_proof_content_type CHECK (content_type IN ('image/jpeg', 'image/png', 'application/pdf')),
    CONSTRAINT ck_payment_proof_size CHECK (declared_size > 0),
    CONSTRAINT ck_payment_proof_available CHECK (
        status <> 'AVAILABLE' OR (file_size IS NOT NULL AND file_sha256 IS NOT NULL AND completed_at IS NOT NULL)),
    CONSTRAINT ck_payment_proof_rejected CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
    CONSTRAINT uq_payment_proof_object UNIQUE (object_key),
    CONSTRAINT uq_payment_proof_tenant UNIQUE (business_id, id),
    CONSTRAINT fk_payment_proof_claim FOREIGN KEY (business_id, claim_id) REFERENCES payment_claim (business_id, id),
    CONSTRAINT fk_payment_proof_uploaded_by
        FOREIGN KEY (business_id, uploaded_by_membership_id) REFERENCES business_membership (business_id, id)
);

CREATE INDEX ix_payment_proof_claim ON payment_proof (claim_id, created_at);
CREATE INDEX ix_payment_proof_abandoned ON payment_proof (created_at) WHERE status = 'AWAITING_UPLOAD';
