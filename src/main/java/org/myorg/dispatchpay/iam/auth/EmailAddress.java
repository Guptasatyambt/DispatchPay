package org.myorg.dispatchpay.iam.auth;

import java.util.Locale;
import java.util.regex.Pattern;

import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;

/**
 * Email address, trimmed and lower-cased so one mailbox is one account. Dots and {@code +tags} are
 * kept as typed: providers differ on whether they matter.
 */
public record EmailAddress(String value) implements OtpRecipient {

    public static final int MAX_LENGTH = 254;

    /** One {@code @}, no spaces, and a dotted domain; the mailbox itself is proven by the code sent to it. */
    private static final Pattern FORMAT = Pattern.compile(
            "[^@\\s]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+");

    public static EmailAddress parse(String raw) {
        if (raw == null) {
            throw invalid();
        }
        String email = raw.strip().toLowerCase(Locale.ROOT);
        if (email.length() > MAX_LENGTH || !FORMAT.matcher(email).matches()) {
            throw invalid();
        }
        return new EmailAddress(email);
    }

    @Override
    public Channel channel() {
        return Channel.EMAIL;
    }

    /** Safe for logs and history: {@code r***@example.com}. */
    @Override
    public String masked() {
        int at = value.indexOf('@');
        return value.charAt(0) + "***" + value.substring(at);
    }

    @Override
    public String toString() {
        return masked();
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "email must be a valid email address");
    }
}
