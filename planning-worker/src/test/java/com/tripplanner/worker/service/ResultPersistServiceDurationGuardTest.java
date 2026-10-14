package com.tripplanner.worker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tripplanner.worker.solver.model.ActivityVar;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-046 守卫：落库活动时长恒为正，被剔除的活动不写库
 *
 * <p>覆盖三层：
 * <ol>
 *   <li>时长/可落库判定（{@code resolveDurationMin} / {@code isPersistable}）</li>
 *   <li>单活动 map 与统计（{@code toActivityMap} / {@code buildStats}）</li>
 *   <li>真实 HTTP 出口：起一个假的 trip-service，直接检查发出去的 JSON 载荷</li>
 * </ol>
 * 反向验证：把 ResultPersistService 还原到 ISSUE-046 修复前，这里应大面积变红
 * （durationMin 出现负数、removed 活动出现在载荷里、buildStats 累加出负总时长）。
 */
@DisplayName("ISSUE-046 落库活动时长非负 / 剔除活动不写库")
class ResultPersistServiceDurationGuardTest {

    private static final int HOUR = 60;

    private static HttpServer server;
    private static String baseUrl;
    /** 假 trip-service 收到的 POST 载荷 */
    private static final List<Map<String, Object>> CAPTURED_VERSIONS = new ArrayList<>();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 脱离 Spring 直接 new：{@code @Value} 字段要手动塞，否则 tripServiceUrl 是 null、
     *  字符串拼接会拼出 "null/api/internal/..." */
    private ResultPersistService newService() {
        ResultPersistService svc = new ResultPersistService(
                WebClient.builder().baseUrl(baseUrl).build(), null);
        ReflectionTestUtils.setField(svc, "tripServiceUrl", baseUrl);
        ReflectionTestUtils.setField(svc, "internalToken", "guard-token");
        return svc;
    }

    @BeforeAll
    static void startFakeTripService() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/internal/trips", exchange -> {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                try (InputStream in = exchange.getRequestBody()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> body = MAPPER.readValue(in.readAllBytes(), Map.class);
                    CAPTURED_VERSIONS.add(body);
                } catch (Exception e) {
                    throw new IOException(e);
                }
                respond(exchange, "{\"versionId\":\"v-guard-1\"}");
                return;
            }
            respond(exchange, "{\"timeStart\":\"2026-05-01T00:00:00\"}");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopFakeTripService() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    // ------------------------------------------------------------------ 工具

    private static ActivityVar act(String id, int start, int end) {
        return ActivityVar.builder().id(id).name(id).type("visit").seq(0)
                .earliestMin(start).latestMin(end).build();
    }

    /** 被 mergeSolutions 剔除的活动：时间窗置 -1 */
    private static ActivityVar removed(String id) {
        return act(id, -1, -1);
    }

    // ------------------------------------------------- 1. 时长 / 可落库判定

    @Test
    @DisplayName("时间窗合法：时长 = latest - earliest")
    void resolveDuration_normalWindow() {
        assertThat(ResultPersistService.resolveDurationMin(act("a", 9 * HOUR, 10 * HOUR + 30)))
                .isEqualTo(90);
    }

    @Test
    @DisplayName("时间窗倒挂：回退到 minDurationMin，不产生负数")
    void resolveDuration_invertedFallsBackToMinDuration() {
        ActivityVar a = act("a", 600, 300).toBuilder().minDurationMin(45).build();
        assertThat(ResultPersistService.resolveDurationMin(a)).isEqualTo(45);
    }

    @Test
    @DisplayName("倒挂且 minDuration=0：回退到 preferredDurationMin")
    void resolveDuration_invertedFallsBackToPreferred() {
        ActivityVar a = act("a", 600, 300).toBuilder()
                .minDurationMin(0).preferredDurationMin(120).build();
        assertThat(ResultPersistService.resolveDurationMin(a)).isEqualTo(120);
    }

    @Test
    @DisplayName("倒挂且无可用时长约束：回退到默认 60 分钟")
    void resolveDuration_invertedFallsBackToDefault() {
        assertThat(ResultPersistService.resolveDurationMin(act("a", 600, 300)))
                .isEqualTo(ResultPersistService.DEFAULT_DURATION_MIN);
    }

    @Test
    @DisplayName("零长活动（end == start）：按兜底时长补齐而不是记 0")
    void resolveDuration_zeroLengthGetsFilled() {
        assertThat(ResultPersistService.resolveDurationMin(act("a", 600, 600)))
                .isEqualTo(ResultPersistService.DEFAULT_DURATION_MIN);
    }

    @Test
    @DisplayName("被剔除活动（时间窗 -1）：时长记 0")
    void resolveDuration_removedIsZero() {
        assertThat(ResultPersistService.resolveDurationMin(removed("r"))).isZero();
        assertThat(ResultPersistService.resolveDurationMin(act("half", 600, -1))).isZero();
    }

    @Test
    @DisplayName("null 活动不炸，时长记 0")
    void resolveDuration_nullSafe() {
        assertThat(ResultPersistService.resolveDurationMin(null)).isZero();
    }

    @Test
    @DisplayName("可落库判定：正常 true，被剔除 false，null false")
    void isPersistable_filtersRemoved() {
        assertThat(ResultPersistService.isPersistable(act("a", 600, 660))).isTrue();
        assertThat(ResultPersistService.isPersistable(removed("r"))).isFalse();
        assertThat(ResultPersistService.isPersistable(null)).isFalse();
    }

    // ------------------------------------------------------ 2. 单活动 / 统计

    @Test
    @DisplayName("倒挂活动的 durationMin 为正，且 scheduledEnd 不早于 scheduledStart")
    void toActivityMap_endNeverBeforeStart() {
        LocalDateTime tripStart = LocalDateTime.of(2026, 5, 1, 0, 0);
        Map<String, Object> map = newService().toActivityMap(act("a", 600, 300), tripStart);

        assertThat((Integer) map.get("durationMin")).isPositive();
        String start = (String) map.get("scheduledStart");
        String end = (String) map.get("scheduledEnd");
        assertThat(LocalDateTime.parse(end)).isAfterOrEqualTo(LocalDateTime.parse(start));
    }

    @Test
    @DisplayName("正常活动的时间与时长照原样落库")
    void toActivityMap_normalActivity() {
        Map<String, Object> map = newService().toActivityMap(
                act("a", 9 * HOUR, 10 * HOUR + 30), LocalDateTime.of(2026, 5, 1, 0, 0));

        assertThat(map.get("scheduledStart")).isEqualTo("2026-05-01T09:00");
        assertThat(map.get("scheduledEnd")).isEqualTo("2026-05-01T10:30");
        assertThat(map.get("durationMin")).isEqualTo(90);
        assertThat(map.get("status")).isEqualTo("scheduled");
    }

    @Test
    @DisplayName("buildStats：负时长不会被累加（倒挂活动按兜底时长计入）")
    void buildStats_neverNegative() {
        List<ActivityVar> activities = List.of(
                act("ok", 9 * HOUR, 10 * HOUR),          // 60
                act("bad", 600, 300),                      // 倒挂 → 60
                removed("gone"),                           // 剔除 → 不计
                act("neg", 0, -500)                        // latest 为负 → 不计
        );

        Map<String, Object> stats = newService().buildStats(activities);

        assertThat((Long) stats.get("totalDurationMin")).isEqualTo(120L);
        assertThat((Long) stats.get("visitDurationMin")).isEqualTo(120L);
        assertThat((Long) stats.get("bufferDurationMin")).isNotNegative();
    }

    @Test
    @DisplayName("buildStats：placeCount 只统计真正落库的活动")
    void buildStats_placeCountExcludesRemoved() {
        List<ActivityVar> activities = List.of(
                act("must", 0, 60).toBuilder().priority("must").build(),
                removed("gone")
        );

        @SuppressWarnings("unchecked")
        Map<String, Object> places = (Map<String, Object>) newService().buildStats(activities).get("placeCount");

        assertThat(places.get("must")).isEqualTo(1L);
        assertThat(places.get("recommended")).isEqualTo(0L);
    }

    @Test
    @DisplayName("buildStats：全被剔除时总时长为 0 而不是负值")
    void buildStats_allRemovedIsZero() {
        Map<String, Object> stats = newService().buildStats(List.of(removed("a"), removed("b")));
        assertThat((Long) stats.get("totalDurationMin")).isZero();
    }

    // ------------------------------------------------- 3. 真实出口载荷校验

    @Test
    @DisplayName("落库载荷：被剔除的活动不出现在 activities 里")
    void doPersist_dropsRemovedActivities() {
        CAPTURED_VERSIONS.clear();
        newService().persistResult("trip-1", null, "task-1", List.of(
                act("keep", 9 * HOUR, 10 * HOUR),
                removed("gone"),
                act("gone2", 0, -400)
        ), Map.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> activities =
                (List<Map<String, Object>>) CAPTURED_VERSIONS.get(0).get("activities");

        assertThat(activities).hasSize(1);
        assertThat(activities.get(0).get("id")).isEqualTo("keep");
    }

    @Test
    @DisplayName("落库载荷：每个活动 durationMin > 0 且结束不早于开始")
    void doPersist_payloadDurationsArePositive() {
        CAPTURED_VERSIONS.clear();
        newService().persistResult("trip-1", null, "task-1", List.of(
                act("a", 9 * HOUR, 10 * HOUR),
                act("b", 600, 300),
                act("c", 12 * HOUR, 12 * HOUR)
        ), Map.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> activities =
                (List<Map<String, Object>>) CAPTURED_VERSIONS.get(0).get("activities");

        assertThat(activities).hasSize(3);
        for (Map<String, Object> a : activities) {
            assertThat((Integer) a.get("durationMin")).isPositive();
            LocalDateTime start = LocalDateTime.parse((String) a.get("scheduledStart"));
            LocalDateTime end = LocalDateTime.parse((String) a.get("scheduledEnd"));
            assertThat(end).isAfter(start);
        }
    }

    @Test
    @DisplayName("落库载荷：stats.totalDurationMin 为正")
    void doPersist_statsArePositive() {
        CAPTURED_VERSIONS.clear();
        newService().persistResult("trip-1", null, "task-1", List.of(
                act("a", 9 * HOUR, 10 * HOUR),
                act("b", 600, 300),
                removed("gone")
        ), Map.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) CAPTURED_VERSIONS.get(0).get("stats");

        // 载荷经 Jackson 往返，long 120 会反序列化成 Integer，统一按 Number 比较
        assertThat(((Number) stats.get("totalDurationMin")).longValue()).isEqualTo(120L);
    }

}
