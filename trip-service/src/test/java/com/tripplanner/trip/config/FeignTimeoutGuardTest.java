package com.tripplanner.trip.config;

import feign.Request;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ISSUE-023（1.38.23）：Feign 读超时必须收敛到秒级个位数、并且可配置。
 *
 * <p>原先 {@code Request.Options(10s, 300s)} —— 单次行程规划最多可以让调用方
 * （以及当时还被类级 {@code @Transactional} 持有的数据库连接）等待 5 分钟。
 * 现在默认 60s read / 10s connect，且允许用
 * {@code trip.feign.connect-timeout-ms} / {@code trip.feign.read-timeout-ms} 覆盖。</p>
 */
class FeignTimeoutGuardTest {

    private static final long MAX_READ_TIMEOUT_MS = 60_000L;
    private static final long MAX_CONNECT_TIMEOUT_MS = 10_000L;

    @Test
    @DisplayName("默认读超时不得超过 60s")
    void defaultReadTimeoutIsBounded() {
        Request.Options options = new FeignConfig().requestOptions();

        assertTrue(options.readTimeoutMillis() > 0, "读超时必须为正数");
        assertTrue(options.readTimeoutMillis() <= MAX_READ_TIMEOUT_MS,
                "读超时过大（" + options.readTimeoutMillis() + "ms），会长时间占用连接");
    }

    @Test
    @DisplayName("默认连接超时不得超过 10s")
    void defaultConnectTimeoutIsBounded() {
        Request.Options options = new FeignConfig().requestOptions();

        assertTrue(options.connectTimeoutMillis() > 0, "连接超时必须为正数");
        assertTrue(options.connectTimeoutMillis() <= MAX_CONNECT_TIMEOUT_MS,
                "连接超时过大（" + options.connectTimeoutMillis() + "ms）");
    }

    @Test
    @DisplayName("超时可通过配置属性覆盖")
    void timeoutsAreConfigurable() {
        FeignConfig config = new FeignConfig();
        ReflectionTestUtils.setField(config, "connectTimeoutMs", 3_000L);
        ReflectionTestUtils.setField(config, "readTimeoutMs", 20_000L);

        Request.Options options = config.requestOptions();

        assertEquals(3_000L, options.connectTimeoutMillis());
        assertEquals(20_000L, options.readTimeoutMillis());
    }
}
