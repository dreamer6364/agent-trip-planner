package com.tripplanner.worker.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.TravelMatrix;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Plan Service 客户端
 * 调用地理编码、路线规划、距离矩阵 API
 *
 * <p>ISSUE-032：两个缓存原本是无 TTL、无淘汰、无上限的 {@code ConcurrentHashMap}，
 * worker 长期运行只增不减直至 OOM。更糟的是矩阵缓存的 key 拼的是活动 id，
 * 而活动 id 在 {@code PlanningOrchestrator} 里默认取
 * {@code UUID.randomUUID()} —— 每个任务都是全新 key，
 * 于是这个缓存一边无限增长、一边命中率恒为 0。</p>
 *
 * <p>三处改动：</p>
 * <ol>
 *     <li>改用 Caffeine：有容量上限 + 写入后过期。矩阵缓存按<b>格子数</b>而不是条目数限容 ——
 *         一个 100×100 的矩阵与 10×10 的矩阵内存差两个数量级，按条目数限容等于没有上限；</li>
 *     <li>矩阵 key 改为"请求本身"（坐标 + 城市 + 出行方式）的稳定哈希 ——
 *         坐标是跨任务稳定的，重规划同一批 POI 能真正命中；</li>
 *     <li>所有 {@code .block()} 之前补 {@code .timeout()}。高德侧挂起时
 *         {@code block()} 会无限阻塞，消费线程卡过 {@code max.poll.interval.ms}
 *         （10 分钟）就会触发反复重平衡。</li>
 * </ol>
 */
@Slf4j
@Service
public class GeocodeClient {

    private final String planServiceUrl;
    private final WebClient webClient;
    private final JsonUtils jsonUtils;

    /** 有界 + 会过期的缓存（原来的 ConcurrentHashMap 三者皆无） */
    private final Cache<String, ActivityVar> geocodeCache;
    private final Cache<String, TravelMatrix> matrixCache;

    private final Duration geocodeTimeout;
    private final Duration matrixTimeout;
    private final Duration routeTimeout;

    public GeocodeClient(WebClient webClient,
                         JsonUtils jsonUtils,
                         @Value("${plan-service.url:http://localhost:8083}") String planServiceUrl,
                         @Value("${geocode.cache.max-size:10000}") long geocodeCacheMaxSize,
                         @Value("${geocode.cache.ttl-hours:24}") long geocodeCacheTtlHours,
                         @Value("${geocode.matrix-cache.max-cells:250000}") long matrixCacheMaxCells,
                         @Value("${geocode.matrix-cache.ttl-hours:6}") long matrixCacheTtlHours,
                         @Value("${geocode.timeout-seconds:15}") long geocodeTimeoutSeconds,
                         @Value("${geocode.matrix-timeout-seconds:30}") long matrixTimeoutSeconds,
                         @Value("${geocode.route-timeout-seconds:15}") long routeTimeoutSeconds) {
        this.webClient = webClient;
        this.jsonUtils = jsonUtils;
        this.planServiceUrl = planServiceUrl;

        this.geocodeCache = Caffeine.newBuilder()
                .maximumSize(Math.max(1, geocodeCacheMaxSize))
                .expireAfterWrite(Math.max(1, geocodeCacheTtlHours), TimeUnit.HOURS)
                .build();

        // 按格子上限而不是条目上限：TravelMatrix 的内存是 O(n²)，按条目数限容等于没有上限
        this.matrixCache = Caffeine.newBuilder()
                .maximumWeight(Math.max(1, matrixCacheMaxCells))
                .weigher((String key, TravelMatrix m) -> (int) Math.min(
                        (long) m.getSize() * m.getSize(), Integer.MAX_VALUE))
                .expireAfterWrite(Math.max(1, matrixCacheTtlHours), TimeUnit.HOURS)
                .build();

        this.geocodeTimeout = Duration.ofSeconds(geocodeTimeoutSeconds);
        this.matrixTimeout = Duration.ofSeconds(matrixTimeoutSeconds);
        this.routeTimeout = Duration.ofSeconds(routeTimeoutSeconds);
    }

    /**
     * 缓存当前条目数（监控 / 回归用）
     *
     * <p>Caffeine 的 {@code estimatedSize()} 不保证精确，且淘汰是异步的 ——
     * 断言"有没有超上限"要留一点收敛时间，不能刚写完就读。</p>
     */
    public long geocodeCacheSize() {
        return geocodeCache.estimatedSize();
    }

    public long matrixCacheSize() {
        return matrixCache.estimatedSize();
    }

    /**
     * 批量地理编码
     */
    public List<ActivityVar> batchGeocode(List<ActivityVar> activities) {
        return batchGeocode(activities, null);
    }

    /**
     * 批量地理编码（带城市，避免跨城同名景点编错）
     */
    public List<ActivityVar> batchGeocode(List<ActivityVar> activities, String city) {
        // 先检查缓存（key 含 city，避免跨城串味）
        String cityKey = city == null ? "" : city;
        List<ActivityVar> toGeocode = activities.stream()
                .filter(a -> a.getLat() == 0 && a.getLng() == 0)
                .filter(a -> geocodeCache.getIfPresent(cityKey + "|" + a.getName()) == null)
                .toList();

        if (!toGeocode.isEmpty()) {
            try {
                java.util.HashMap<String, Object> request = new java.util.HashMap<>();
                request.put("queries", toGeocode.stream().map(ActivityVar::getName).toList());
                if (city != null && !city.isBlank()) {
                    request.put("city", city);
                }

                Map<String, Object> response = webClient.post()
                        .uri(planServiceUrl + "/api/plan/batch-geocode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(request)
                        .retrieve()
                        .bodyToMono(Map.class)
                        .timeout(geocodeTimeout)
                        .block();

                if (response != null) {
                    Object dataObj = response.get("data");
                    Map<String, Object> dataMap = dataObj instanceof Map ? (Map<String, Object>) dataObj : response;
                    List<Map<String, Object>> results = (List<Map<String, Object>>) dataMap.get("results");

                    for (int i = 0; i < results.size() && i < toGeocode.size(); i++) {
                        Map<String, Object> r = results.get(i);
                        ActivityVar act = toGeocode.get(i);
                        if (Boolean.TRUE.equals(r.get("success"))) {
                            act.setLat(((Number) r.get("lat")).doubleValue());
                            act.setLng(((Number) r.get("lng")).doubleValue());
                            geocodeCache.put(cityKey + "|" + act.getName(), act);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("批量地理编码失败，使用本地估算: {}", e.getMessage());
                // 回退：使用默认坐标
            }
        }

        // 合并结果
        return activities.stream().map(act -> {
            if (act.getLat() == 0 && act.getLng() == 0) {
                ActivityVar cached = geocodeCache.getIfPresent(cityKey + "|" + act.getName());
                if (cached != null) {
                    return act.toBuilder().lat(cached.getLat()).lng(cached.getLng()).build();
                }
            }
            return act;
        }).toList();
    }

    /**
     * 获取距离矩阵
     */
    public TravelMatrix getDistanceMatrix(List<ActivityVar> activities, String city) {
        String cacheKey = buildMatrixCacheKey(activities, city, "drive");
        TravelMatrix cached = matrixCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> points = (List<Map<String, Object>>) (List<?>) activities.stream()
                    .<Map<String, Object>>map(a -> Map.of("lat", a.getLat(), "lng", a.getLng()))
                    .toList();

            java.util.HashMap<String, Object> request = new java.util.HashMap<>();
            request.put("points", points);
            request.put("mode", "drive");
            if (city != null && !city.isBlank()) {
                request.put("city", city);
            }
            
            Map<String, Object> response = webClient.post()
                    .uri(planServiceUrl + "/api/plan/map/distance-matrix")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(matrixTimeout)
                    .block();

            TravelMatrix matrix = parseMatrixResponse(response, activities.size());
            matrixCache.put(cacheKey, matrix);
            return matrix;
        } catch (Exception e) {
            log.warn("获取距离矩阵失败，使用直线距离估算: {}", e.getMessage());
            return buildFallbackMatrix(activities);
        }
    }

    /**
     * 获取距离矩阵 (默认模式)
     */
    public TravelMatrix getDistanceMatrix(List<ActivityVar> activities) {
        return getDistanceMatrix(activities, null);
    }

    /**
     * 丰富路线信息 - 调用高德 API 获取活动间详细路线
     * 返回每个活动附带到下一活动的路线详情
     */
    public List<ActivityVar> enrichRoutes(List<ActivityVar> activities, TravelMatrix travelMatrix) {
        if (activities == null || activities.size() < 2) return activities;

        List<ActivityVar> result = new java.util.ArrayList<>();
        for (int i = 0; i < activities.size(); i++) {
            ActivityVar act = activities.get(i);
            if (act.isTransit() || act.isBuffer()) {
                result.add(act);
                continue;
            }

            // Find next non-transit activity for route info
            ActivityVar next = null;
            for (int j = i + 1; j < activities.size(); j++) {
                if (!activities.get(j).isTransit() && !activities.get(j).isBuffer()) {
                    next = activities.get(j);
                    break;
                }
            }

            if (next != null && act.getLat() != 0 && act.getLng() != 0
                    && next.getLat() != 0 && next.getLng() != 0) {
                try {
                    String mode = act.getTransportMode() != null ? act.getTransportMode() : "transit";
                    Map<String, Object> routeResp = webClient.post()
                            .uri(planServiceUrl + "/api/plan/map/route")
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(Map.of(
                                    "originLat", act.getLat(),
                                    "originLng", act.getLng(),
                                    "destLat", next.getLat(),
                                    "destLng", next.getLng(),
                                    "mode", mode
                            ))
                            .retrieve()
                            .bodyToMono(Map.class)
                            .timeout(routeTimeout)
                            .block();

                    if (routeResp != null) {
                        Object dataObj = routeResp.get("data");
                        Map<String, Object> data = dataObj instanceof Map ? (Map<String, Object>) dataObj : routeResp;
                        Boolean success = (Boolean) data.get("success");
                        if (Boolean.TRUE.equals(success)) {
                            Number dur = (Number) data.get("duration");
                            Number dist = (Number) data.get("distance");
                            String polyline = (String) data.get("polyline");
                            act = act.toBuilder()
                                    .travelDurationMin(dur != null ? (int) Math.ceil(dur.intValue() / 60.0) : 0)
                                    .travelDistanceM(dist != null ? dist.intValue() : 0)
                                    .routePolyline(polyline)
                                    .build();
                        }
                    }
                } catch (Exception e) {
                    log.debug("获取路线详情失败: {} -> {}: {}", act.getName(), next.getName(), e.getMessage());
                }
            }
            result.add(act);
        }
        return result;
    }

    private TravelMatrix parseMatrixResponse(Map<String, Object> response, int size) {
        if (response == null) {
            return TravelMatrix.createDefault(size, null, Map.of(
                    "walk", 0, "transit", 1, "drive", 2, "bike", 3
            ));
        }

        // ApiResponse wraps data in "data" field
        Object dataObj = response.get("data");
        Map<String, Object> data = dataObj instanceof Map ? (Map<String, Object>) dataObj : response;

        // DistanceMatrixResponse has "distances" (double[][]) and "durations" (int[][])
        double[][] distances = null;
        int[][] durations = null;

        Object distObj = data.get("distances");
        if (distObj instanceof List) {
            @SuppressWarnings("unchecked")
            List<List<Number>> distList = (List<List<Number>>) distObj;
            distances = new double[distList.size()][];
            for (int i = 0; i < distList.size(); i++) {
                distances[i] = distList.get(i).stream().mapToDouble(Number::doubleValue).toArray();
            }
        }

        Object durObj = data.get("durations");
        if (durObj instanceof List) {
            @SuppressWarnings("unchecked")
            List<List<Number>> durList = (List<List<Number>>) durObj;
            durations = new int[durList.size()][];
            for (int i = 0; i < durList.size(); i++) {
                durations[i] = durList.get(i).stream().mapToInt(Number::intValue).toArray();
            }
        }

        // Build TravelMatrix with real data
        Map<String, Integer> modeIndex = Map.of("walk", 0, "transit", 1, "drive", 2, "bike", 3);
        int modeCount = modeIndex.size();
        int[][][] times = new int[size][size][modeCount];

        if (distances != null && durations != null) {
            // Use real durations from Amap (duration is in seconds, convert to minutes)
            for (int i = 0; i < size && i < durations.length; i++) {
                for (int j = 0; j < size && j < durations[i].length; j++) {
                    int durMin = (int) Math.ceil(durations[i][j] / 60.0);
                    for (Map.Entry<String, Integer> entry : modeIndex.entrySet()) {
                        times[i][j][entry.getValue()] = durMin;
                    }
                }
            }
            log.info("使用高德真实距离矩阵: {}x{}", distances.length, distances[0].length);
        } else if (distances != null) {
            // Only distances available, estimate time
            for (int i = 0; i < size && i < distances.length; i++) {
                for (int j = 0; j < size && j < distances[i].length; j++) {
                    for (Map.Entry<String, Integer> entry : modeIndex.entrySet()) {
                        times[i][j][entry.getValue()] = estimateTime(distances[i][j], entry.getKey());
                    }
                }
            }
            log.info("使用高德距离矩阵（时间估算）: {}x{}", distances.length, distances[0].length);
        } else {
            log.warn("距离矩阵数据为空，使用默认估算");
            return TravelMatrix.createDefault(size, null, modeIndex);
        }

        // Convert distances to int meters
        int[][] distInt = new int[size][size];
        for (int i = 0; i < size && i < distances.length; i++) {
            for (int j = 0; j < size && j < distances[i].length; j++) {
                distInt[i][j] = (int) distances[i][j];
            }
        }

        return TravelMatrix.builder()
                .size(size)
                .travelTimeMinutes(times)
                .distanceMeters(distInt)
                .modeIndex(modeIndex)
                .build();
    }

    private int estimateTime(double distanceMeters, String mode) {
        double speedMps = switch (mode.toLowerCase()) {
            case "walk" -> 1.4;
            case "bike" -> 5.0;
            case "transit" -> 8.3;
            case "drive" -> 13.9;
            default -> 5.0;
        };
        return (int) Math.ceil(distanceMeters / speedMps / 60.0);
    }

    private TravelMatrix buildFallbackMatrix(List<ActivityVar> activities) {
        int n = activities.size();
        int[][] distances = new int[n][n];
        
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i != j) {
                    distances[i][j] = (int) com.tripplanner.common.util.GeoUtils.distance(
                            activities.get(i).getLat(), activities.get(i).getLng(),
                            activities.get(j).getLat(), activities.get(j).getLng()
                    );
                }
            }
        }
        
        return TravelMatrix.createDefault(n, distances, Map.of(
                "walk", 0, "transit", 1, "drive", 2, "bike", 3
        ));
    }

    /**
     * 矩阵缓存 key
     *
     * <p>此前拼的是活动 id，而活动 id 在 {@code PlanningOrchestrator} 里默认是
     * {@code UUID.randomUUID()} —— 每个任务都是全新 key，缓存只增不减且命中率恒为 0。
     * 改为对"请求本身"取稳定哈希：距离矩阵只取决于坐标序列 + 城市 + 出行方式，
     * 这些跨任务稳定，重规划同一批 POI 能真正命中。</p>
     *
     * <p>坐标取 6 位小数（约 0.1 米）后再拼接，避免浮点尾数差异造成同一地点算出不同 key；
     * 整体做一次 SHA-256 —— 50 个活动的坐标串有一千多字符，直接当 key 太占内存。</p>
     */
    private String buildMatrixCacheKey(List<ActivityVar> activities, String city, String mode) {
        StringBuilder sb = new StringBuilder(32);
        sb.append(mode == null ? "drive" : mode).append('|').append(city == null ? "" : city).append('|');
        for (ActivityVar a : activities) {
            sb.append(String.format("%.6f,%.6f;", a.getLat(), a.getLng()));
        }
        return sha256Hex(sb.toString());
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制实现的算法，走到这里说明运行时被裁剪过。
            // 退回原始串当 key：key 变长、缓存效率下降，但绝不影响正确性。
            log.warn("SHA-256 不可用，矩阵缓存改用原始串作为 key: {}", e.getMessage());
            return input;
        }
    }
}