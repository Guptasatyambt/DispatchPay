-- Firebase phone sign-in: the Firebase user id last seen for each account. The mobile stays the
-- identity; the uid is kept for support and moves to whichever account last signed in with it.
ALTER TABLE user_account ADD COLUMN firebase_uid VARCHAR(128);

CREATE UNIQUE INDEX ux_user_account_firebase_uid ON user_account (firebase_uid) WHERE firebase_uid IS NOT NULL;
