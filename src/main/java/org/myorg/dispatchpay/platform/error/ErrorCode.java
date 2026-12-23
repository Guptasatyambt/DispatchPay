package org.myorg.dispatchpay.platform.error;

import org.springframework.http.HttpStatus;

/** Stable, client-facing error codes. Clients branch on {@code code}, never on message text. */
public enum ErrorCode {

    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    INVALID_OTP(HttpStatus.UNAUTHORIZED),
    INVALID_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED),
    ACCESS_DENIED(HttpStatus.FORBIDDEN),
    ACCOUNT_DISABLED(HttpStatus.FORBIDDEN),
    MEMBERSHIP_SUSPENDED(HttpStatus.FORBIDDEN),
    PROFILE_INCOMPLETE(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    CONFLICT(HttpStatus.CONFLICT),
    VERSION_CONFLICT(HttpStatus.CONFLICT),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT),
    ALREADY_MEMBER(HttpStatus.CONFLICT),
    INVITATION_ALREADY_USED(HttpStatus.CONFLICT),
    FILE_NOT_UPLOADED(HttpStatus.CONFLICT),
    IMPORT_COMMIT_UNAVAILABLE(HttpStatus.CONFLICT),
    INSUFFICIENT_STOCK(HttpStatus.CONFLICT),
    OPENING_STOCK_EXISTS(HttpStatus.CONFLICT),
    CREDIT_LIMIT_EXCEEDED(HttpStatus.CONFLICT),
    INVALID_ORDER_STATE(HttpStatus.CONFLICT),
    QUANTITY_EXCEEDS_REMAINING(HttpStatus.CONFLICT),
    INVALID_DISPATCH_STATE(HttpStatus.CONFLICT),
    REVERSAL_WINDOW_CLOSED(HttpStatus.CONFLICT),
    INVALID_RETURN_STATE(HttpStatus.CONFLICT),
    OVER_ADJUSTMENT(HttpStatus.CONFLICT),
    INVALID_APPROVAL_STATE(HttpStatus.CONFLICT),
    DUPLICATE_PAYMENT_REFERENCE(HttpStatus.CONFLICT),
    INVALID_CLAIM_STATE(HttpStatus.CONFLICT),
    PROOF_LIMIT_REACHED(HttpStatus.CONFLICT),
    OVER_ALLOCATION(HttpStatus.CONFLICT),
    INVALID_PAYMENT_STATE(HttpStatus.CONFLICT),
    DUPLICATE_CHEQUE(HttpStatus.CONFLICT),
    DUPLICATE_BANK_REFERENCE(HttpStatus.CONFLICT),
    INVALID_CHEQUE_STATE(HttpStatus.CONFLICT),
    INVALID_CREDIT_STATE(HttpStatus.CONFLICT),
    DUPLICATE_BANK_ACCOUNT(HttpStatus.CONFLICT),
    INVALID_ALLOCATION_STATE(HttpStatus.CONFLICT),
    INVALID_VOICE_STATE(HttpStatus.CONFLICT),
    INVITATION_EXPIRED(HttpStatus.GONE),
    INVITATION_SUPERSEDED(HttpStatus.GONE),
    RESYNC_REQUIRED(HttpStatus.GONE),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT),
    PRODUCT_INACTIVE(HttpStatus.UNPROCESSABLE_CONTENT),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT),
    IDEMPOTENCY_KEY_INVALID(HttpStatus.UNPROCESSABLE_CONTENT),
    BUSINESS_NOT_SELECTED(HttpStatus.UNPROCESSABLE_CONTENT),
    APP_UPDATE_REQUIRED(HttpStatus.UPGRADE_REQUIRED),
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    /** Fallback code for framework-raised errors that carry only an HTTP status. */
    static ErrorCode forStatus(int status) {
        return switch (status) {
            case 401 -> UNAUTHENTICATED;
            case 403 -> ACCESS_DENIED;
            case 404 -> NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 409 -> CONFLICT;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            case 422 -> VALIDATION_FAILED;
            case 429 -> TOO_MANY_REQUESTS;
            case 503 -> SERVICE_UNAVAILABLE;
            default -> status >= 500 ? INTERNAL_ERROR : MALFORMED_REQUEST;
        };
    }
}
