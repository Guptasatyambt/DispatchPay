package org.myorg.dispatchpay.iam.auth;


import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.myorg.dispatchpay.iam.auth.otp.OtpService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.myorg.dispatchpay.iam.auth.AuthDtos.TokenResponse;
import org.myorg.dispatchpay.iam.auth.AuthDtos.OtpRequestAccepted;
import org.springframework.web.bind.annotation.RequestBody;
import org.myorg.dispatchpay.iam.auth.AuthDtos.OtpRequest;
import org.myorg.dispatchpay.iam.auth.AuthDtos.OtpVerifyRequest;

@RestController
@RequestMapping("/v1/auth/otp")
@ConditionalOnProperty(
        prefix = "app.auth.otp",
        name = "enabled",
        havingValue = "true"
)
public class OtpController {

    private static final String GENERIC_OTP_MESSAGE =
            "If the number can receive SMS, a code has been sent";

    private final OtpService otpService;
    private final AuthService authService;

    public OtpController(
            OtpService otpService,
            AuthService authService
    ) {
        this.otpService = otpService;
        this.authService = authService;
    }

    @PostMapping("/request")
    public ResponseEntity<OtpRequestAccepted> requestOtp(
            @Valid @RequestBody OtpRequest body,
            HttpServletRequest request
    ) {
        var issued = otpService.request(
                MobileNumber.parse(body.mobile()),
                body.deviceId(),
                request.getRemoteAddr()
        );

        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new OtpRequestAccepted(
                        GENERIC_OTP_MESSAGE,
                        issued.validity().toSeconds(),
                        issued.resendAfter().toSeconds()
                ));
    }

    @PostMapping("/verify")
    public ResponseEntity<TokenResponse> verifyOtp(
            @Valid @RequestBody OtpVerifyRequest body,
            HttpServletRequest request
    ) {
        var tokens = authService.verifyOtp(
                MobileNumber.parse(body.mobile()),
                body.code(),
                body.deviceId(),
                body.deviceName(),
                request.getRemoteAddr()
        );

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(TokenResponse.from(tokens));
    }
}