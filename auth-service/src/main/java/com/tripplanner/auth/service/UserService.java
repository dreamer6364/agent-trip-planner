package com.tripplanner.auth.service;

import com.tripplanner.auth.dto.request.RegisterRequest;
import com.tripplanner.auth.dto.request.UpdatePasswordRequest;
import com.tripplanner.auth.dto.request.UpdateProfileRequest;
import com.tripplanner.auth.dto.response.UserProfileResponse;
import com.tripplanner.auth.entity.User;
import com.tripplanner.auth.exception.AuthException;
import com.tripplanner.common.util.ClientIpResolver;
import com.tripplanner.auth.repository.UserRepository;
import com.tripplanner.auth.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * 用户核心业务服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class UserService implements UserDetailsService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final UserPreferenceService userPreferenceService;
    private final AvatarStorageService avatarStorageService;
    private final LoginAttemptService loginAttemptService;

    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        User user = userRepository.findByEmail(email);
        if (user == null) {
            throw new UsernameNotFoundException("用户不存在: " + email);
        }
        return buildUserPrincipal(user);
    }

    /**
     * 用户注册
     */
    public User register(RegisterRequest request) {
        if (!request.isPasswordMatch()) {
            throw AuthException.passwordMismatch();
        }

        if (userRepository.findByEmail(request.getEmail()) != null) {
            throw AuthException.emailAlreadyExists();
        }

        User user = new User();
        user.setId(UUID.randomUUID().toString());
        user.setEmail(request.getEmail());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setName(request.getName());
        user.setStatus("active");
        user.setPreferences("{}");

        userRepository.insert(user);

        // 初始化默认偏好
        userPreferenceService.initDefaultPreference(user.getId());

        log.info("用户注册成功: {}", user.getEmail());
        return user;
    }

    /**
     * 用户登录验证（无请求上下文时使用，按来源 IP 未知计入兜底分桶）
     */
    public User authenticate(String email, String password) {
        return authenticate(email, password, ClientIpResolver.UNKNOWN);
    }

    /**
     * 用户登录验证
     *
     * <p>ISSUE-024（1.38.24）：此前这里只有"查邮箱 + BCrypt 比对"，既没有失败计数、
     * 没有退避、也没有锁定 —— 攻击者可以对任意邮箱无限次提交密码而不触发任何阻断
     * （网关限流在那之前又是失效的，见 ISSUE-005）。现在：</p>
     * <ol>
     *   <li>先查是否被锁定，锁定则直接 429 —— 注意这一步<b>早于</b>任何查库与 BCrypt 比对，
     *       BCrypt 是刻意设计成慢的，被拿来持续攻击会白白烧 CPU；</li>
     *   <li>密码错误 / 邮箱不存在都记一次失败（邮箱不存在同样计数，避免用失败计数差做用户枚举）；</li>
     *   <li>校验通过则清零计数。</li>
     * </ol>
     *
     * @param email    登录邮箱
     * @param password 明文密码
     * @param clientIp 来源 IP（用于失败计数分桶，未知传 {@link ClientIpResolver#UNKNOWN}）
     */
    public User authenticate(String email, String password, String clientIp) {
        loginAttemptService.assertNotLocked(email, clientIp);

        User user = userRepository.findByEmail(email);
        if (user == null) {
            loginAttemptService.recordFailure(email, clientIp);
            throw AuthException.invalidCredentials();
        }

        if (!"active".equals(user.getStatus())) {
            // 禁用/注销属于账号终态，记失败没有意义（也避免攻击者借此把账号进一步锁死）
            throw AuthException.accountDisabled();
        }

        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            loginAttemptService.recordFailure(email, clientIp);
            throw AuthException.invalidCredentials();
        }

        loginAttemptService.resetOnSuccess(email, clientIp);

        // 更新最后登录时间
        userRepository.updateLastLoginAt(user.getId(), LocalDateTime.now());

        return user;
    }

    /**
     * 根据 ID 查找用户
     */
    public User findById(String userId) {
        User user = userRepository.selectById(userId);
        if (user == null || "deleted".equals(user.getStatus())) {
            throw AuthException.accountNotFound();
        }
        return user;
    }

    /**
     * 获取用户档案
     */
    public UserProfileResponse getProfile(String userId) {
        User user = findById(userId);
        return buildProfile(user);
    }

    /**
     * 落库新上传的头像 URL，并清理被替换的旧上传文件（预设/外部 URL 不在管理范围）
     */
    public UserProfileResponse assignAvatar(String userId, String avatarUrl) {
        User user = findById(userId);
        String oldAvatarUrl = user.getAvatarUrl();
        user.setAvatarUrl(avatarUrl);
        userRepository.updateById(user);
        avatarStorageService.deleteIfManaged(oldAvatarUrl);
        log.info("用户头像已更新: userId={}, {}", userId, avatarUrl);
        return buildProfile(user);
    }

    /**
     * 更新个人信息
     */
    public UserProfileResponse updateProfile(String userId, com.tripplanner.auth.dto.request.UpdateProfileRequest request) {
        User user = findById(userId);
        String oldAvatarUrl = user.getAvatarUrl();
        if (request.getName() != null) {
            user.setName(request.getName());
        }
        if (request.getAvatarUrl() != null) {
            user.setAvatarUrl(request.getAvatarUrl());
        }
        userRepository.updateById(user);
        // 头像被替换或清空时，回收旧的上传文件（形如 /api/auth/avatars/{uuid}.{ext}）
        if (request.getAvatarUrl() != null && !request.getAvatarUrl().equals(oldAvatarUrl)) {
            avatarStorageService.deleteIfManaged(oldAvatarUrl);
        }
        return buildProfile(user);
    }

    private UserProfileResponse buildProfile(User user) {
        return UserProfileResponse.builder()
                .id(user.getId())
                .email(user.getEmail())
                .name(user.getName())
                .avatarUrl(user.getAvatarUrl())
                .status(user.getStatus())
                .lastLoginAt(user.getLastLoginAt())
                .createdAt(user.getCreatedAt())
                .build();
    }

    /**
     * 修改密码
     */
    public void updatePassword(String userId, com.tripplanner.auth.dto.request.UpdatePasswordRequest request) {
        User user = findById(userId);
        if (!request.isPasswordMatch()) {
            throw AuthException.passwordMismatch();
        }
        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPasswordHash())) {
            throw AuthException.currentPasswordIncorrect();
        }
        user.setPasswordHash(passwordEncoder.encode(request.getNewPassword()));
        userRepository.updateById(user);
    }

    /** 批量查询显示名单次上限（防止接口被滥用） */
    private static final int MAX_NAME_LOOKUP_BATCH = 100;

    /**
     * 批量获取用户显示名（公开行程卡片展示作者用户名用）
     * 仅返回状态有效且昵称非空的用户；缺失项由调用方自行回退（如回退到 userId）
     */
    @Transactional(readOnly = true)
    public Map<String, String> getDisplayNames(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = userIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .limit(MAX_NAME_LOOKUP_BATCH)
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return userRepository.selectBatchIds(ids).stream()
                .filter(u -> u != null
                        && !"deleted".equals(u.getStatus())
                        && u.getName() != null
                        && !u.getName().isBlank())
                .collect(Collectors.toMap(User::getId, User::getName, (a, b) -> a));
    }

    private UserPrincipal buildUserPrincipal(User user) {
        return new UserPrincipal(
                user.getId(),
                user.getEmail(),
                user.getPasswordHash(),
                user.getName(),
                user.getStatus(),
                List.of("USER")
        );
    }
}