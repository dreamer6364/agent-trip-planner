package com.tripplanner.auth.service;

import com.tripplanner.auth.dto.request.RegisterRequest;
import com.tripplanner.auth.entity.User;
import com.tripplanner.auth.exception.AuthException;
import com.tripplanner.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ISSUE-024（1.38.24）：登录链路必须接入失败计数 / 退避 / 锁定。
 *
 * <p>修复前 {@code authenticate} 只有"查邮箱 + BCrypt 比对"，连续一万次错误密码不会留下
 * 任何信号：这里把主流程还原到修复前（仅回退主类，计数服务保留以通过编译），
 * 下面 5 个用例全部失败 —— 修复后全部通过。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserServiceLoginLockoutTest {

    private static final String EMAIL = "alice@example.com";
    private static final String IP = "203.0.113.9";

    @Mock
    private UserRepository userRepository;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private UserPreferenceService userPreferenceService;
    @Mock
    private AvatarStorageService avatarStorageService;
    @Mock
    private LoginAttemptService loginAttemptService;

    @InjectMocks
    private UserService userService;

    private User existing;

    @BeforeEach
    void setUp() {
        existing = new User();
        existing.setId("u-1");
        existing.setEmail(EMAIL);
        existing.setPasswordHash("$2a$10$hashed");
        existing.setStatus("active");
    }

    @Test
    @DisplayName("已被锁定时：直接拒绝，且不进入查库 / BCrypt 比对")
    void lockedAccount_isRejectedBeforeAnyPasswordWork() {
        doThrow(AuthException.tooManyAttempts(600L))
                .when(loginAttemptService).assertNotLocked(EMAIL, IP);

        AuthException ex = assertThrows(AuthException.class,
                () -> userService.authenticate(EMAIL, "whatever", IP));

        assertEquals("TOO_MANY_ATTEMPTS", ex.getCode());
        assertEquals(429, ex.getHttpStatus());
        verify(userRepository, never()).findByEmail(anyString());
        verifyNoInteractions(passwordEncoder);
    }

    @Test
    @DisplayName("密码错误：记一次失败，且不清零计数")
    void wrongPassword_recordsFailure() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(existing);
        when(passwordEncoder.matches("bad-password", existing.getPasswordHash())).thenReturn(false);

        AuthException ex = assertThrows(AuthException.class,
                () -> userService.authenticate(EMAIL, "bad-password", IP));

        assertEquals("INVALID_CREDENTIALS", ex.getCode());
        verify(loginAttemptService).recordFailure(EMAIL, IP);
        verify(loginAttemptService, never()).resetOnSuccess(any(), any());
    }

    @Test
    @DisplayName("邮箱不存在：同样记一次失败（避免用计数差异做用户枚举）")
    void unknownEmail_recordsFailure() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(null);

        AuthException ex = assertThrows(AuthException.class,
                () -> userService.authenticate(EMAIL, "bad-password", IP));

        assertEquals("INVALID_CREDENTIALS", ex.getCode());
        verify(loginAttemptService).recordFailure(EMAIL, IP);
    }

    @Test
    @DisplayName("密码正确：清零计数并刷新最后登录时间")
    void correctPassword_resetsCounter() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(existing);
        when(passwordEncoder.matches("good-password", existing.getPasswordHash())).thenReturn(true);

        User result = userService.authenticate(EMAIL, "good-password", IP);

        assertEquals("u-1", result.getId());
        verify(loginAttemptService).resetOnSuccess(EMAIL, IP);
        verify(loginAttemptService, never()).recordFailure(any(), any());
        verify(userRepository).updateLastLoginAt(eq("u-1"), any());
    }

    @Test
    @DisplayName("账号禁用：属于账号终态，不再累计失败（避免二次恶化账号可用性）")
    void disabledAccount_doesNotRecordFailure() {
        existing.setStatus("disabled");
        when(userRepository.findByEmail(EMAIL)).thenReturn(existing);

        AuthException ex = assertThrows(AuthException.class,
                () -> userService.authenticate(EMAIL, "good-password", IP));

        assertEquals("ACCOUNT_DISABLED", ex.getCode());
        verify(loginAttemptService, never()).recordFailure(any(), any());
        verifyNoInteractions(passwordEncoder);
    }

    @Test
    @DisplayName("无 IP 上下文调用：仍会做锁定校验（兜底 unknown 分桶）")
    void withoutIp_stillChecksLock() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(existing);
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(true);

        User result = userService.authenticate(EMAIL, "good-password");

        assertNotNull(result);

        verify(loginAttemptService).assertNotLocked(EMAIL, "unknown");
        verify(loginAttemptService).resetOnSuccess(EMAIL, "unknown");
    }

    @Test
    @DisplayName("回归护栏：注册不受失败计数影响")
    void register_isUnaffected() {
        RegisterRequest request = new RegisterRequest();
        request.setEmail("bob@example.com");
        request.setPassword("pass12345");
        request.setConfirmPassword("pass12345");
        request.setName("Bob");
        when(userRepository.findByEmail("bob@example.com")).thenReturn(null);
        when(passwordEncoder.encode("pass12345")).thenReturn("$2a$10$hash");

        User registered = userService.register(request);

        assertNotNull(registered);
        verifyNoInteractions(loginAttemptService);
    }
}
