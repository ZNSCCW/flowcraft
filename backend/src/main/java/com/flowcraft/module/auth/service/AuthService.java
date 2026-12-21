package com.flowcraft.module.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.config.JwtTokenProvider;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.module.auth.dto.AuthDtos.AuthResponse;
import com.flowcraft.module.auth.dto.AuthDtos.LoginRequest;
import com.flowcraft.module.auth.dto.AuthDtos.RegisterRequest;
import com.flowcraft.module.auth.dto.AuthDtos.UserProfile;
import com.flowcraft.module.auth.entity.SysUser;
import com.flowcraft.module.auth.mapper.SysUserMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final FlowCraftProperties properties;

    public AuthService(SysUserMapper sysUserMapper,
                       PasswordEncoder passwordEncoder,
                       JwtTokenProvider jwtTokenProvider,
                       FlowCraftProperties properties) {
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
        this.properties = properties;
    }

    public AuthResponse register(RegisterRequest req) {
        String normalizedUsername = req.username().trim();
        Long existing = sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, normalizedUsername));
        if (existing != null && existing > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "Username already exists");
        }

        SysUser user = new SysUser();
        user.setUsername(normalizedUsername);
        user.setPasswordHash(passwordEncoder.encode(req.password()));
        user.setNickname((req.nickname() == null || req.nickname().isBlank())
                ? normalizedUsername
                : req.nickname().trim());
        user.setRole("USER");
        user.setStatus(1);
        try {
            sysUserMapper.insert(user);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "Username already exists");
        }

        return buildAuthResponse(user);
    }

    public AuthResponse login(LoginRequest req) {
        SysUser user = sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, req.username().trim()));
        if (user == null || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Account is disabled");
        }
        return buildAuthResponse(user);
    }

    public UserProfile getProfile(Long userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "User not found");
        }
        return new UserProfile(user.getId(), user.getUsername(), user.getNickname(), user.getRole());
    }

    private AuthResponse buildAuthResponse(SysUser user) {
        SecurityUser securityUser = new SecurityUser(user.getId(), user.getUsername(), user.getRole());
        String token = jwtTokenProvider.createToken(securityUser);
        UserProfile profile = new UserProfile(user.getId(), user.getUsername(), user.getNickname(), user.getRole());
        return new AuthResponse(token, properties.getJwt().getExpirationSeconds(), profile);
    }
}
