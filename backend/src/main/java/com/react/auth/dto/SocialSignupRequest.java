package com.react.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SocialSignupRequest(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Email @Size(max = 255) String email,
        @NotBlank @Size(max = 128) String verificationToken,
        @NotBlank @Size(max = 32) String termsVersion,
        @NotBlank @Size(max = 32) String privacyVersion,
        @NotBlank @Size(max = 128) String pendingToken
) {}
