package org.myorg.dispatchpay.iam.user;

import java.util.UUID;

/**
 * Global identity. The email is the proven sign-in identity; the mobile is a profile detail the user
 * adds after sign-up, required for business use but not verified. Business access comes from
 * memberships, never from the account itself.
 */
public record UserAccount(UUID id, String email, String mobile, Status status) {

    public enum Status {
        ACTIVE, DISABLED
    }

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    /** Whether the user has added the mobile that business use requires. */
    public boolean isProfileComplete() {
        return mobile != null;
    }
}
