package org.myorg.dispatchpay.iam.auth;

/** How the app proves a mobile number. Both are always accepted; configuration picks the app's default. */
public enum SignInMethod {

    /** Firebase Phone Auth on the device, exchanged at {@code POST /v1/auth/firebase}. */
    FIREBASE,

    /** Server-issued SMS code via {@code POST /v1/auth/otp/request} and {@code /otp/verify}. */
    OTP
}
