package com.flowcraft.module.auth.controller;

import com.flowcraft.common.ApiResponse;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.module.auth.dto.AuthDtos.AuthResponse;
import com.flowcraft.module.auth.dto.AuthDtos.LoginRequest;
import com.flowcraft.module.auth.dto.AuthDtos.RegisterRequest;
import com.flowcraft.module.auth.dto.AuthDtos.UserProfile;
import com.flowcraft.module.auth.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public ApiResponse<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ApiResponse.ok(authService.register(request));
    }

    @PostMapping("/login")
    public ApiResponse<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        return ApiResponse.ok(authService.login(request));
    }

    @GetMapping("/me")
    public ApiResponse<UserProfile> me(@AuthenticationPrincipal SecurityUser currentUser) {
        return ApiResponse.ok(authService.getProfile(currentUser.userId()));
    }
}
