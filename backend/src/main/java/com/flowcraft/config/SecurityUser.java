package com.flowcraft.config;

public record SecurityUser(
        Long userId,
        String username,
        String role
) {
}
