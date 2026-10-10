package com.tripplanner.auth.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.exception.TokenException;
import com.tripplanner.common.security.TokenBlacklistKeys;
import com.tripplanner.common.util.JsonUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Refresh Token 轮换与重放检测测试（ISSUE-026）。
 *
 * <p>用一个"内存版 Redis"驱动真实的 {@link RefreshTokenService}：轮换 / 墓碑 / 家族吊销
 * 这些逻辑错了就会静默放行，只有把整套流程跑一遍才看得出问题。</p>
 *
 * <p>修复前的对应行为：{@code validateAndGetUserId} 只读不删、{@code /refresh} 原样回传同一个
 * token —— 同一个 token 刷新 N 次都成功，永远没有"第二个人在用"的信号。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RefreshTokenRotationTest {

    private static final String USER_ID = "u-1";
    private static final String DEVICE = "device-A";

    @Mock
    private RedisTemplate<String, Object> redis;

    @Mock
    private ValueOperations<String, Object> valueOps;

    @Mock
    private SetOperations<String, Object> setOps;

    /** 内存版 Redis：key → value（TTL 不模拟，轮换逻辑不依赖 TTL 到期） */
    private final Map<String, Object> store = new HashMap<>();
    private final Map<String, Set<Object>> sets = new HashMap<>();

    private RefreshTokenService service;

    @BeforeEach
    void setUp() {
        store.clear();
        sets.clear();

        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.opsForSet()).thenReturn(setOps);
        when(redis.expire(anyString(), anyLong(), any())).thenReturn(true);
        when(redis.delete(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0, String.class);
            Object removedValue = store.remove(key);
            Set<Object> removedSet = sets.remove(key);
            return removedValue != null || removedSet != null;
        });

        when(valueOps.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0, String.class)));
        // ValueOperations#set 返回 void，只能用 doAnswer 形式打桩
        doAnswer(inv -> {
            store.put(inv.getArgument(0, String.class), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), any(), anyLong(), any());

        when(setOps.add(anyString(), any())).thenAnswer(inv -> {
            sets.computeIfAbsent(inv.getArgument(0, String.class), k -> new HashSet<>())
                    .add(inv.getArgument(1));
            return 1L;
        });
        when(setOps.remove(anyString(), any())).thenAnswer(inv -> {
            Set<Object> set = sets.get(inv.getArgument(0, String.class));
            return set != null && set.remove(inv.getArgument(1)) ? 1L : 0L;
        });
        when(setOps.members(anyString())).thenAnswer(inv ->
                Set.copyOf(sets.getOrDefault(inv.getArgument(0, String.class), Set.of())));

        JwtConfig jwtConfig = new JwtConfig();
        ReflectionTestUtils.setField(jwtConfig, "refreshTokenExpiryDays", 30);
        service = new RefreshTokenService(redis, jwtConfig, new JsonUtils(new ObjectMapper()));
    }

    // ------------------------------------------------------------------ 轮换

    @Test
    @DisplayName("刷新必须换发新的 refresh token，旧的那张当场作废")
    void rotate_issuesNewToken_andInvalidatesOld() {
        String oldToken = service.createRefreshToken(USER_ID, DEVICE);

        RefreshTokenService.RotationResult rotated = service.rotate(oldToken, DEVICE);

        assertThat(rotated.userId()).isEqualTo(USER_ID);
        assertThat(rotated.refreshToken()).isNotEqualTo(oldToken)
                .as("旧实现原样回传同一个 token，截获者可无限续期 —— ISSUE-026 的漏洞本体");
        assertThat(store.get(TokenBlacklistKeys.refreshIndexKey(oldToken))).isNull();
        assertThat(store.get("refresh_token:" + USER_ID + ":" + DEVICE)).isNotNull();
    }

    @Test
    @DisplayName("轮换后的新 token 可以继续使用（不能把正常用户挡在门外）")
    void rotate_newToken_isUsable() {
        String first = service.createRefreshToken(USER_ID, DEVICE);
        String second = service.rotate(first, DEVICE).refreshToken();

        assertThatCode(() -> service.rotate(second, DEVICE))
                .as("合法客户端持有的一定是最新那张，必须能继续刷新")
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ 重放

    @Test
    @DisplayName("ISSUE-026 核心：旧 refresh token 二次使用 = 重放，必须拒绝")
    void rotate_replayOfOldToken_isRejected() {
        String first = service.createRefreshToken(USER_ID, DEVICE);
        service.rotate(first, DEVICE);

        assertThatThrownBy(() -> service.rotate(first, DEVICE))
                .isInstanceOf(TokenException.class)
                .hasMessageContaining("已吊销全部会话");
    }

    @Test
    @DisplayName("检测到重放即吊销该用户全部设备的会话（家族吊销）")
    void rotate_replay_revokesWholeFamily() {
        String other = service.createRefreshToken(USER_ID, "device-B");
        String first = service.createRefreshToken(USER_ID, DEVICE);
        service.createRefreshToken(USER_ID, "device-C");
        service.rotate(first, DEVICE);

        assertThatThrownBy(() -> service.rotate(first, DEVICE))
                .isInstanceOf(TokenException.class);

        assertThat(store.get(TokenBlacklistKeys.refreshIndexKey(other)))
                .as("同一用户其它设备的 refresh token 也必须一并作废")
                .isNull();
        assertThat(sets.get("device:" + USER_ID)).isNullOrEmpty();
    }

    @Test
    @DisplayName("登出后再拿旧 refresh token 刷新，同样按重放处理")
    void revokeThenRotate_isRejected() {
        String token = service.createRefreshToken(USER_ID, DEVICE);
        service.revokeRefreshToken(token, DEVICE);

        assertThatThrownBy(() -> service.rotate(token, DEVICE))
                .as("用户已明确下线，任何残留使用都该被当作异常")
                .isInstanceOf(TokenException.class);
    }

    // ------------------------------------------------------------------ 无效输入

    @Test
    @DisplayName("从未签发过的 token 一律拒绝")
    void rotate_unknownToken_isRejected() {
        assertThatThrownBy(() -> service.rotate("not-a-token", DEVICE))
                .isInstanceOf(TokenException.class);
    }

    @Test
    @DisplayName("空白 token 一律拒绝")
    void rotate_blankToken_isRejected() {
        assertThatThrownBy(() -> service.rotate("  ", DEVICE))
                .isInstanceOf(TokenException.class);
    }

    @Test
    @DisplayName("换设备拿着别的设备的 token 刷新 —— 拒绝")
    void rotate_deviceMismatch_isRejected() {
        String token = service.createRefreshToken(USER_ID, DEVICE);

        assertThatThrownBy(() -> service.rotate(token, "device-other"))
                .isInstanceOf(TokenException.class);
    }

    // ------------------------------------------------------------------ 全量撤销 / 索引

    @Test
    @DisplayName("撤销全部设备：清理本体的同时清掉反向索引")
    void revokeAllUserTokens_clearsIndexToo() {
        String token = service.createRefreshToken(USER_ID, DEVICE);

        service.revokeAllUserTokens(USER_ID);

        assertThat(store.get("refresh_token:" + USER_ID + ":" + DEVICE)).isNull();
        assertThat(store.get(TokenBlacklistKeys.refreshIndexKey(token))).isNull();
    }

    @Test
    @DisplayName("反向索引取代 KEYS 全表扫描：刷新/撤销路径不得再调用 keys()")
    void noKeysScanAnymore() {
        String token = service.createRefreshToken(USER_ID, DEVICE);
        service.rotate(token, DEVICE);
        service.revokeAllUserTokens(USER_ID);

        verify(redis, never()).keys(anyString());
        verify(redis, never()).keys(any());
    }

    @Test
    @DisplayName("创建时写入反向索引，且不带任何已消费墓碑")
    void create_writesIndex() {
        String token = service.createRefreshToken(USER_ID, DEVICE);

        assertThat(store.get(TokenBlacklistKeys.refreshIndexKey(token)))
                .isEqualTo(USER_ID + "|" + DEVICE);
        assertThat(store).doesNotContainKey(TokenBlacklistKeys.refreshConsumedKey(token));
    }

    @Test
    @DisplayName("延长有效期时索引同步延期，避免出现『本体还在、索引先没』的假失效")
    void extendExpiry_extendsIndexToo() {
        String token = service.createRefreshToken(USER_ID, DEVICE);

        service.extendTokenExpiry(USER_ID, DEVICE, 10);

        verify(redis).expire(eq("refresh_token:" + USER_ID + ":" + DEVICE), eq(40L), any());
        verify(redis).expire(eq(TokenBlacklistKeys.refreshIndexKey(token)), eq(40L), any());
    }
}
