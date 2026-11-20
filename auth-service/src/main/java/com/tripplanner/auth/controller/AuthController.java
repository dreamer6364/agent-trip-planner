package com.tripplanner.auth.controller;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.dto.request.LoginRequest;
import com.tripplanner.auth.dto.request.RefreshTokenRequest;
import com.tripplanner.auth.dto.request.RegisterRequest;
import com.tripplanner.auth.dto.request.UpdatePasswordRequest;
import com.tripplanner.auth.dto.request.UpdateProfileRequest;
import com.tripplanner.auth.dto.response.LoginResponse;
import com.tripplanner.auth.dto.response.UserProfileResponse;
import com.tripplanner.auth.service.JwtTokenService;
import com.tripplanner.auth.service.UserService;
import com.tripplanner.auth.util.BearerTokenResolver;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.ClientIpResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 认证控制器
 */
@Tag(name = "认证授权", description = "注册、登录、Token 刷新、登出、用户信息")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;
    private final JwtTokenService jwtTokenService;
    private final JwtConfig jwtConfig;

    @Operation(summary = "用户注册")
    @PostMapping("/register")
    public ResponseEntity<ApiResponse<LoginResponse>> register(@Valid @RequestBody RegisterRequest request) {
        var user = userService.register(request);
        var tokens = jwtTokenService.generateTokens(
                new com.tripplanner.auth.security.UserPrincipal(
                        user.getId(), user.getEmail(), user.getPasswordHash(),
                        user.getName(), user.getStatus(), List.of("USER")
                ),
                null
        );
        return ResponseEntity.ok(ApiResponse.success(buildLoginResponse(user, tokens)));
    }

    @Operation(summary = "用户登录")
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        // ISSUE-024(1.38.24)：把来源 IP 交给失败计数做分桶 —— 网关已把客户端 IP 写进 X-Forwarded-For
        String clientIp = ClientIpResolver.resolve(httpRequest);
        var user = userService.authenticate(request.getEmail(), request.getPassword(), clientIp);
        String deviceId = request.getDeviceId() != null ? request.getDeviceId() : httpRequest.getHeader("X-Device-Id");
        var tokens = jwtTokenService.generateTokens(
                new com.tripplanner.auth.security.UserPrincipal(
                        user.getId(), user.getEmail(), user.getPasswordHash(),
                        user.getName(), user.getStatus(), List.of("USER")
                ),
                deviceId
        );
        return ResponseEntity.ok(ApiResponse.success(buildLoginResponse(user, tokens)));
    }

    @Operation(summary = "刷新 Access Token")
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<LoginResponse>> refresh(
            @Valid @RequestBody RefreshTokenRequest request,
            HttpServletRequest httpRequest
    ) {
        String deviceId = request.getDeviceId() != null ? request.getDeviceId() : httpRequest.getHeader("X-Device-Id");
        // ISSUE-026：刷新 = 轮换。旧 refresh token 当场作废并返回一张新的，
        // 旧的那张再被使用会命中重放检测，进而吊销该用户全部会话
        JwtTokenService.TokenPair tokens = jwtTokenService.rotateTokens(request.getRefreshToken(), deviceId);

        return ResponseEntity.ok(ApiResponse.success(LoginResponse.builder()
                .accessToken(tokens.accessToken())
                .refreshToken(tokens.refreshToken())
                .tokenType("Bearer")
                .expiresIn(tokens.expiresIn())
                .build()));
    }

    @Operation(summary = "用户登出 (撤销 Refresh Token + 吊销当前 Access Token)")
    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @AuthenticationPrincipal com.tripplanner.auth.security.JwtAuthenticationToken auth,
            HttpServletRequest request
    ) {
        String deviceId = request.getHeader("X-Device-Id");
        String refreshToken = request.getHeader("X-Refresh-Token");

        if (auth != null && refreshToken != null) {
            jwtTokenService.revokeRefreshToken(refreshToken, deviceId);
        }

        // ISSUE-026：access token 是无状态 JWT，不吊销的话"登出"之后它还能全权限用满 15 分钟。
        // 这里把它按 jti 记进吊销名单（TTL = 令牌剩余有效期），网关与各资源服务会同步拒绝。
        jwtTokenService.revokeAccessToken(BearerTokenResolver.resolve(request));

        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @Operation(summary = "获取当前用户信息")
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<UserProfileResponse>> getCurrentUser(
            @AuthenticationPrincipal com.tripplanner.auth.security.JwtAuthenticationToken auth
    ) {
        if (auth == null) {
            return ResponseEntity.status(401).body(ApiResponse.error("UNAUTHORIZED", "未登录"));
        }
        UserProfileResponse profile = userService.getProfile(auth.getUserId());
        return ResponseEntity.ok(ApiResponse.success(profile));
    }

    @Operation(summary = "更新个人信息")
    @PutMapping("/me")
    public ResponseEntity<ApiResponse<UserProfileResponse>> updateProfile(
            @AuthenticationPrincipal com.tripplanner.auth.security.JwtAuthenticationToken auth,
            @Valid @RequestBody UpdateProfileRequest request
    ) {
        UserProfileResponse profile = userService.updateProfile(auth.getUserId(), request);
        return ResponseEntity.ok(ApiResponse.success(profile));
    }

    @Operation(summary = "修改密码")
    @PutMapping("/me/password")
    public ResponseEntity<ApiResponse<Void>> updatePassword(
            @AuthenticationPrincipal com.tripplanner.auth.security.JwtAuthenticationToken auth,
            @Valid @RequestBody UpdatePasswordRequest request,
            HttpServletRequest httpRequest
    ) {
        userService.updatePassword(auth.getUserId(), request);
        // ISSUE-026：改密必须让全部设备的会话失效。原来这里是 revokeRefreshToken("", null)
        // —— 空串永远匹配不到任何 token，等于什么都没做（TODO 挂了很久的假实现）
        jwtTokenService.revokeAllRefreshTokens(auth.getUserId());
        // 当前这张 access token 也要吊销，否则改完密码本设备仍是"已登录"状态
        jwtTokenService.revokeAccessToken(BearerTokenResolver.resolve(httpRequest));
        // ISSUE-028：上面两步只管得住"已知"的令牌 —— refresh 全撤了、本机这张也进名单了，
        // 可攻击者在别的设备上那张早就签发好的 access token，服务端连它的 jti 都不知道。
        // 自增用户代次，让该用户此前签发的整批令牌一次性作废，这才是改密码该有的补救效果。
        jwtTokenService.bumpUserTokenVersion(auth.getUserId());
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    private LoginResponse buildLoginResponse(com.tripplanner.auth.entity.User user, JwtTokenService.TokenPair tokens) {
        return LoginResponse.builder()
                .accessToken(tokens.accessToken())
                .refreshToken(tokens.refreshToken())
                .tokenType("Bearer")
                .expiresIn(tokens.expiresIn())
                .user(UserProfileResponse.builder()
                        .id(user.getId())
                        .email(user.getEmail())
                        .name(user.getName())
                        .avatarUrl(user.getAvatarUrl())
                        .status(user.getStatus())
                        .lastLoginAt(user.getLastLoginAt())
                        .createdAt(user.getCreatedAt())
                        .build())
                .build();
    }
}