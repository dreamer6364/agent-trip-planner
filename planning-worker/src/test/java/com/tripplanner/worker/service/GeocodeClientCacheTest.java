package com.tripplanner.worker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.TravelMatrix;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GeocodeClient 缓存与超时回归测试
 *
 * <p>ISSUE-032：两个缓存原本是无 TTL / 无淘汰 / 无上限的 {@code ConcurrentHashMap}；
 * 矩阵缓存的 key 拼的是活动 id，而活动 id 在 {@code PlanningOrchestrator} 里默认是
 * {@code UUID.randomUUID()} —— 于是它一边无限增长、一边命中率恒为 0。
 * 同时三处 {@code .block()} 前都没有 {@code .timeout()}，下游挂起时消费线程会无限阻塞。</p>
 *
 * <p>WebClient 用 {@code exchangeFunction} 打桩：不需要网络，也不需要 mock 一长串
 * 流式 API；返回 {@code Mono.never()} 就能真实复现"下游不响应"。</p>
 */
class GeocodeClientCacheTest {

    private static final String URL = "http://stub";

    private final JsonUtils jsonUtils = new JsonUtils(new ObjectMapper());

    /** 计数：判断缓存到底有没有命中（命中则下游不被调用） */
    private final AtomicInteger downstreamCalls = new AtomicInteger();

    private WebClient stub(Map<String, Object> body) {
        return WebClient.builder()
                .baseUrl(URL)
                .exchangeFunction(req -> {
                    downstreamCalls.incrementAndGet();
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .body(jsonUtils.toJson(body))
                            .build());
                })
                .build();
    }

    /** 下游永不响应 —— 复现高德挂起 */
    private WebClient hanging() {
        return WebClient.builder()
                .baseUrl(URL)
                .exchangeFunction(req -> {
                    downstreamCalls.incrementAndGet();
                    return Mono.never();
                })
                .build();
    }

    private GeocodeClient client(WebClient webClient) {
        return client(webClient, 10_000L, 250_000L, 15L);
    }

    private GeocodeClient client(WebClient webClient, long geocodeMax, long matrixCells, long timeoutSeconds) {
        return new GeocodeClient(webClient, jsonUtils, URL,
                geocodeMax, 24L, matrixCells, 6L,
                timeoutSeconds, timeoutSeconds, timeoutSeconds);
    }

    private static ActivityVar activity(String id, String name, double lat, double lng) {
        return ActivityVar.builder().id(id).name(name).lat(lat).lng(lng).build();
    }

    private static String randomId() {
        return UUID.randomUUID().toString();
    }

    private static Map<String, Object> matrixBody() {
        return Map.of("data", Map.of(
                "distances", List.of(List.of(0, 1200), List.of(1200, 0)),
                "durations", List.of(List.of(0, 900), List.of(900, 0))));
    }

    private static Map<String, Object> geocodeBody() {
        return Map.of("data", Map.of("results", List.of(
                Map.of("success", true, "lat", 31.2304, "lng", 121.4737))));
    }

    @Test
    @DisplayName("矩阵缓存按坐标命中：两个任务只换 id、坐标相同 → 下游只被调用一次（修复前恒为两次）")
    void matrixCacheHitsWhenOnlyActivityIdsDiffer() {
        GeocodeClient c = client(stub(matrixBody()));

        // 模拟两个不同任务：PlanningOrchestrator 给每个活动发的都是全新 UUID
        List<ActivityVar> task1 = List.of(
                activity(randomId(), "外滩", 31.2400, 121.4900),
                activity(randomId(), "豫园", 31.2270, 121.4920));
        List<ActivityVar> task2 = List.of(
                activity(randomId(), "外滩", 31.2400, 121.4900),
                activity(randomId(), "豫园", 31.2270, 121.4920));

        TravelMatrix m1 = c.getDistanceMatrix(task1, "上海");
        TravelMatrix m2 = c.getDistanceMatrix(task2, "上海");

        assertThat(m1).isSameAs(m2);
        assertThat(downstreamCalls.get())
                .as("坐标相同就应该复用矩阵 —— 修复前 key 含随机 UUID，这里必然是 2")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("矩阵缓存不会把不同坐标的行程串味")
    void differentCoordinatesDoNotCollide() {
        GeocodeClient c = client(stub(matrixBody()));

        c.getDistanceMatrix(List.of(
                activity("a", "A", 31.2400, 121.4900),
                activity("b", "B", 31.2270, 121.4920)), "上海");
        c.getDistanceMatrix(List.of(
                activity("a", "A", 39.9042, 116.4074),
                activity("b", "B", 39.9080, 116.3970)), "北京");

        assertThat(downstreamCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("矩阵缓存有上限：按格数限容，不会无限增长")
    void matrixCacheIsBounded() {
        // 2 个活动的矩阵权重 = 4 格；上限 12 格 → 最多留 3 条
        GeocodeClient c = client(stub(matrixBody()), 10_000L, 12L, 15L);

        for (int i = 0; i < 30; i++) {
            double lat = 30.0 + i * 0.01;
            c.getDistanceMatrix(List.of(
                    activity("a" + i, "A", lat, 120.0),
                    activity("b" + i, "B", lat + 0.001, 120.0)), "上海");
        }

        long deadline = System.currentTimeMillis() + 5_000;
        while (c.matrixCacheSize() > 3 && System.currentTimeMillis() < deadline) {
            sleepQuietly(50);
        }

        assertThat(c.matrixCacheSize())
                .as("缓存必须在上限内（修复前是无上限的 ConcurrentHashMap，这里会是 30）")
                .isLessThanOrEqualTo(3);
    }

    @Test
    @DisplayName("地理编码缓存有上限，且同名同城只查一次")
    void geocodeCacheIsBoundedAndHits() {
        GeocodeClient c = client(stub(geocodeBody()), 5L, 250_000L, 15L);

        List<ActivityVar> same = List.of(activity("x", "东方明珠", 0, 0));
        c.batchGeocode(same, "上海");
        c.batchGeocode(same, "上海");

        assertThat(downstreamCalls.get()).as("同名同城应命中缓存").isEqualTo(1);

        for (int i = 0; i < 40; i++) {
            c.batchGeocode(List.of(activity("n" + i, "POI-" + i, 0, 0)), "上海");
        }

        long deadline = System.currentTimeMillis() + 5_000;
        while (c.geocodeCacheSize() > 5 && System.currentTimeMillis() < deadline) {
            sleepQuietly(50);
        }

        assertThat(c.geocodeCacheSize())
                .as("缓存必须在上限内（修复前是无上限的 ConcurrentHashMap）")
                .isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("下游不响应时距离矩阵在超时后降级为直线估算，而不是无限阻塞")
    void matrixCallTimesOutInsteadOfHanging() {
        GeocodeClient c = client(hanging(), 10_000L, 250_000L, 1L);

        List<ActivityVar> acts = List.of(
                activity("a", "A", 31.2400, 121.4900),
                activity("b", "B", 31.2270, 121.4920));

        TravelMatrix m = withDeadline(15, () -> c.getDistanceMatrix(acts, "上海"));

        assertThat(m).as("超时后必须返回降级矩阵，不能把异常抛给调用方").isNotNull();
    }

    @Test
    @DisplayName("下游不响应时批量地理编码在超时后降级，线程不被挂住")
    void geocodeCallTimesOutInsteadOfHanging() {
        GeocodeClient c = client(hanging(), 10_000L, 250_000L, 1L);

        List<ActivityVar> result = withDeadline(15, () -> c.batchGeocode(
                List.of(activity("a", "A", 0, 0)), "上海"));

        assertThat(result).hasSize(1);
    }

    @Test
    @DisplayName("下游不响应时路线详情在超时后跳过，不拖垮整个 enrichRoutes")
    void routeCallTimesOutInsteadOfHanging() {
        GeocodeClient c = client(hanging(), 10_000L, 250_000L, 1L);

        List<ActivityVar> acts = List.of(
                activity("a", "A", 31.2400, 121.4900),
                activity("b", "B", 31.2270, 121.4920));

        List<ActivityVar> enriched = withDeadline(15, () -> c.enrichRoutes(acts, null));

        assertThat(enriched).hasSize(2);
    }

    /**
     * 在独立线程里跑，并给出截止时间。
     *
     * <p>直接在本线程调用的话，一旦超时约束被改坏，测试会<b>永久挂住</b>而不是失败 ——
     * 那种"红不起来"的守卫等于没有。这里改成超时即断言失败；执行线程设为守护线程，
     * 万一 {@code block()} 不响应中断，也不会拖住 JVM 退出。</p>
     */
    private static <T> T withDeadline(long seconds, java.util.function.Supplier<T> call) {
        java.util.concurrent.ThreadFactory daemon = r -> {
            Thread t = new Thread(r, "geocode-deadline");
            t.setDaemon(true);
            return t;
        };
        var exec = java.util.concurrent.Executors.newSingleThreadExecutor(daemon);
        try {
            return exec.submit(call::get).get(seconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("调用未在 " + seconds + "s 内返回：超时约束失效，消费线程被挂住");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            exec.shutdownNow();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
