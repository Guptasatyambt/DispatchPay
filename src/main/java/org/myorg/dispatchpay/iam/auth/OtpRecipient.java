package org.myorg.dispatchpay.iam.auth;

/** Where a one-time code goes: an email (sign-in) or an SMS number (kept for later use). */
public sealed interface OtpRecipient permits EmailAddress, MobileNumber {

    enum Channel {
        EMAIL, SMS
    }

    Channel channel();

    /** The normalized address the challenge is keyed by. */
    String value();

    /** Safe for logs. */
    String masked();
}
