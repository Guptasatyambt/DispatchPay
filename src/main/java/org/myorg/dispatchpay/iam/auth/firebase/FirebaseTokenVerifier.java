package org.myorg.dispatchpay.iam.auth.firebase;

/**
 * Checks a Firebase ID token produced by phone sign-in on the device. Implementations throw
 * {@code ApiException(INVALID_FIREBASE_TOKEN)} for any token that must not open a session.
 */
public interface FirebaseTokenVerifier {

    /** Identity proven by a verified token: the Firebase user id and its E.164 phone number. */
    record FirebaseIdentity(String uid, String phoneNumber) {
    }

    FirebaseIdentity verify(String idToken);
}
