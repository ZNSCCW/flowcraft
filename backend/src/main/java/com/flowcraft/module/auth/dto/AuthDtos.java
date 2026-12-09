package com.flowcraft.module.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(
            @NotBlank(message = "Username is required")
            @Size(min = 3, max = 32, message = "Username must be 3-32 characters")
            String username,

            @NotBlank(message = "Password is required")
            @Size(min = 6, max = 64, message = "Password must be 6-64 characters")
            String password,

            @Size(max = 32, message = "Nickname must be at most 32 characters")
            String nickname
    ) {
    }

    public record LoginRequest(
            @NotBlank(message = "Username is required")
            String username,

            @NotBlank(message = "Password is required")
            String password
    ) {
    }

    public record UserProfile(
            Long id,
            String username,
            String nickname,
            String role
    ) {
    }

    public record AuthResponse(
            String accessToken,
            long expiresIn,
            UserProfile user
    ) {
    }
}
