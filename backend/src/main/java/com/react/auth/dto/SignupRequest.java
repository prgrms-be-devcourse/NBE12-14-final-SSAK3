package com.react.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SignupRequest(

        @NotBlank
        @Email
        @Size(max = 255)
        String email,

        @NotBlank
        @Size(min = 8, max = 72)
        String password,

        @NotBlank
        @Size(max = 100)
        String name,

        @NotBlank @Size(max = 128) String verificationToken,
        @NotBlank @Size(max = 16) String termsVersion,
        @NotBlank @Size(max = 16) String privacyVersion

) {
}
