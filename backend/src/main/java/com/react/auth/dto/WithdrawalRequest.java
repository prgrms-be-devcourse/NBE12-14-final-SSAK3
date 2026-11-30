package com.react.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record WithdrawalRequest(@NotBlank @Size(max = 255) String password,
                                @NotBlank @Size(max = 128) String confirmationToken) {}
