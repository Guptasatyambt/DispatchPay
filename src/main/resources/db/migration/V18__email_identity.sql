-- Email becomes the sign-in identity, proven by a code sent to it. The mobile is a profile detail
-- the user adds after signing up: required before any business access, but neither verified nor
-- unique. Firebase sign-in is gone. Accounts created before this have no email and cannot sign in.

ALTER TABLE user_account ADD COLUMN email VARCHAR(254);
ALTER TABLE user_account ADD CONSTRAINT uq_user_account_email UNIQUE (email);
ALTER TABLE user_account ALTER COLUMN mobile DROP NOT NULL;
ALTER TABLE user_account DROP CONSTRAINT uq_user_account_mobile;

DROP INDEX ux_user_account_firebase_uid;
ALTER TABLE user_account DROP COLUMN firebase_uid;

-- One-time codes go to an email or (kept for later use) an SMS number.
ALTER TABLE otp_challenge RENAME COLUMN mobile TO recipient;
ALTER TABLE otp_challenge ALTER COLUMN recipient TYPE VARCHAR(254);
ALTER TABLE otp_challenge ADD COLUMN channel VARCHAR(8) NOT NULL DEFAULT 'SMS';
ALTER TABLE otp_challenge ALTER COLUMN channel DROP DEFAULT;
ALTER TABLE otp_challenge ADD CONSTRAINT ck_otp_challenge_channel CHECK (channel IN ('SMS', 'EMAIL'));

DROP INDEX ux_otp_challenge_active_mobile;
CREATE UNIQUE INDEX ux_otp_challenge_active_recipient ON otp_challenge (channel, recipient) WHERE status = 'ACTIVE';

-- Invitations are bound to an email and sent to it. Open mobile invitations can no longer be
-- accepted by anyone, so they are closed; accepted ones keep their mobile as history.
ALTER TABLE worker_invitation ADD COLUMN email VARCHAR(254);
ALTER TABLE worker_invitation ALTER COLUMN mobile DROP NOT NULL;

UPDATE worker_invitation SET status = 'SUPERSEDED', closed_at = now()
WHERE status = 'PENDING' AND email IS NULL;

ALTER TABLE worker_invitation ADD CONSTRAINT ck_worker_invitation_invitee
    CHECK (email IS NOT NULL OR mobile IS NOT NULL);

DROP INDEX uq_worker_invitation_pending;
CREATE UNIQUE INDEX uq_worker_invitation_pending ON worker_invitation (business_id, email)
    WHERE status = 'PENDING';
