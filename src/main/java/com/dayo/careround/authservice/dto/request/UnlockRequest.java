package com.dayo.careround.authservice.dto.request;

import jakarta.validation.constraints.NotBlank;

public record UnlockRequest(@NotBlank String refreshToken, @NotBlank String password) {}
