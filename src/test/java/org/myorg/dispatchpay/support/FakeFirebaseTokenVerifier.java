package org.myorg.dispatchpay.support;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.myorg.dispatchpay.iam.auth.firebase.FirebaseTokenVerifier;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Accepts only tokens it issued; stands in for Google's signature and claim checks. */
@Component
@Profile("test")
public class FakeFirebaseTokenVerifier implements FirebaseTokenVerifier {

    private final Map<String, FirebaseIdentity> issued = new ConcurrentHashMap<>();

    /** Returns a token that verifies as the given Firebase user and phone number. */
    public String issue(String uid, String phoneNumber) {
        String token = "fake-firebase-" + UUID.randomUUID();
        issued.put(token, new FirebaseIdentity(uid, phoneNumber));
        return token;
    }

    @Override
    public FirebaseIdentity verify(String idToken) {
        FirebaseIdentity identity = issued.get(idToken);
        if (identity == null) {
            throw new ApiException(ErrorCode.INVALID_FIREBASE_TOKEN, "The sign-in token is invalid or has expired");
        }
        return identity;
    }

    public void reset() {
        issued.clear();
    }
}
