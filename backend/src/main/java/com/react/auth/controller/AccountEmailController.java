package com.react.auth.controller;

import com.react.auth.service.AccountEmailService;
import com.react.auth.security.HostPrincipal;
import com.react.global.response.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AccountEmailController {
    private final AccountEmailService emails;

    public record Address(@NotBlank @Email @Size(max = 255) String email) {}
    public record Confirmation(@NotBlank @Email @Size(max = 255) String email,
                               @NotBlank @Pattern(regexp = "[0-9]{6}") String code) {}
    public record SignupProof(String verificationToken) {}
    public record PasswordReset(@NotBlank @Size(max = 128) String token,
                                @NotBlank @Size(min = 8, max = 72) String password) {}

    @PostMapping("/email/send")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void send(@Valid @RequestBody Address request) {
        emails.sendCode(request.email());
    }

    @PostMapping("/email/verify")
    public ApiResponse<SignupProof> verify(@Valid @RequestBody Confirmation request) {
        return ApiResponse.of(new SignupProof(emails.verifyCode(request.email(), request.code())));
    }

    @PostMapping("/account/find")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void find(@Valid @RequestBody Address request) {
        emails.findAccount(request.email());
    }

    @PostMapping("/password/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void forgot(@Valid @RequestBody Address request, Authentication authentication) {
        emails.requestReset(request.email(), hostId(authentication));
    }

    @PostMapping("/password/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(@Valid @RequestBody PasswordReset request, Authentication authentication) {
        emails.resetPassword(request.token(), request.password(), hostId(authentication));
    }

    private static Long hostId(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof HostPrincipal)) return null;
        return HostPrincipal.requireUserId(authentication);
    }
}
