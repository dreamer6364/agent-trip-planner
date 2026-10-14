package com.tripplanner.plan.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.plan.config.MapApiConfig;
import com.tripplanner.plan.dto.response.GeocodeResponse;
import com.tripplanner.plan.dto.response.RouteResponse;
import com.tripplanner.plan.repository.GeocodeCacheRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部地图 API 响应解析的健壮性守卫（ISSUE-045）
 *
 * <p>这些解析分支只在高德/百度返回脏数据时才走到：
 * <ul>
 *   <li>响应体为空（超时、网关返回空 body）；</li>
 *   <li>{@code status != 1} 且没有 {@code info} 字段（限流、key 失效常见）；</li>
 *   <li>{@code route} / {@code paths} / {@code location} 等字段缺失或格式非法。</li>
 * </ul>
 * 原实现在这些分支上要么 NPE、要么数组越界、要么 NumberFormatException，
 * 而外层 {@code catch (Exception)} 会把它们兜成"高德骑行规划失败: null"这类文案，
 * 真正的失败原因被彻底盖掉，排查时只能看到一串 NPE。
 *
 * <p>解析方法因此是<b>包级可见</b>（不是 private）：走公开入口要靠 mock WebClient
 * 的整条响应式链路，很难稳定覆盖这些分支，直接调用解析方法才是可靠的守卫。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AmapResponseParseRobustnessTest {

    @Mock
    private MapApiConfig mapApiConfig;

    @Mock
    private WebClient amapWebClient;

    @Mock
    private WebClient baiduWebClient;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private GeocodeCacheRepository geocodeCacheRepository;

    @Mock
    private JsonUtils jsonUtils;

    private RouteService routeService;
    private GeocodeService geocodeService;

    @BeforeEach
    void setUp() {
        routeService = new RouteService(mapApiConfig, amapWebClient, baiduWebClient, redisTemplate, jsonUtils);
        geocodeService = new GeocodeService(mapApiConfig, amapWebClient, baiduWebClient,
                redisTemplate, geocodeCacheRepository, jsonUtils);
    }

    // ==================== RouteService.parseAmapRouteResponse ====================

    @Test
    @DisplayName("路线解析 - 响应为 null - 应失败且给出明确文案，不得 NPE")
    void parseRoute_nullResponse_shouldFailWithoutNpe() {
        RouteResponse resp = routeService.parseAmapRouteResponse(null, "drive");
        assertFalse(resp.isSuccess());
        assertNotNull(resp.getErrorMessage());
        assertTrue(resp.getErrorMessage().contains("空响应"),
                "错误信息应说明是空响应，实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - status!=1 且无 info - 应兜底 UNKNOWN_ERROR，不得 NPE")
    void parseRoute_errorWithoutInfo_shouldFallbackToUnknown() {
        RouteResponse resp = routeService.parseAmapRouteResponse(Map.of("status", "0"), "drive");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("UNKNOWN_ERROR"),
                "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - status!=1 且有 info - 应透出高德的真实错误原因")
    void parseRoute_errorWithInfo_shouldKeepAmapReason() {
        RouteResponse resp = routeService.parseAmapRouteResponse(
                Map.of("status", "0", "info", "INVALID_USER_KEY"), "drive");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("INVALID_USER_KEY"),
                "限流/key 失效的原因不能丢，实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - status=1 但缺 route 字段 - 应失败不得 NPE")
    void parseRoute_missingRoute_shouldFail() {
        RouteResponse resp = routeService.parseAmapRouteResponse(Map.of("status", "1"), "drive");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("route"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - paths 为 null - 应失败不得 NPE")
    void parseRoute_nullPaths_shouldFail() {
        RouteResponse resp = routeService.parseAmapRouteResponse(
                Map.of("status", "1", "route", new HashMap<String, Object>()), "drive");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("paths"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - paths 为空列表 - 应失败不得越界")
    void parseRoute_emptyPaths_shouldFail() {
        RouteResponse resp = routeService.parseAmapRouteResponse(
                Map.of("status", "1", "route", Map.of("paths", List.of())), "drive");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("paths"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("路线解析 - 正常响应 - 应解析出距离/时长/折线")
    void parseRoute_normalResponse_shouldSucceed() {
        RouteResponse resp = routeService.parseAmapRouteResponse(
                Map.of("status", "1",
                        "route", Map.of("paths", List.of(
                                Map.of("distance", "1500", "duration", "900", "polyline", "a;b;c")))),
                "drive");
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals(1500.0, resp.getDistance());
        assertEquals(900, resp.getDuration());
        assertEquals("a;b;c", resp.getPolyline());
    }

    // ==================== RouteService.parseAmapTransitResponse ====================

    @Test
    @DisplayName("公交解析 - 响应为 null - 应失败且给出明确文案，不得 NPE")
    void parseTransit_nullResponse_shouldFailWithoutNpe() {
        RouteResponse resp = routeService.parseAmapTransitResponse(null);
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("空响应"), "实际: " + resp.getErrorMessage());
        assertEquals("transit", resp.getMode());
    }

    @Test
    @DisplayName("公交解析 - status!=1 且无 info - 应兜底 UNKNOWN_ERROR")
    void parseTransit_errorWithoutInfo_shouldFallbackToUnknown() {
        RouteResponse resp = routeService.parseAmapTransitResponse(Map.of("status", "0"));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("UNKNOWN_ERROR"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("公交解析 - 缺 route 字段 - 应失败不得 NPE")
    void parseTransit_missingRoute_shouldFail() {
        RouteResponse resp = routeService.parseAmapTransitResponse(Map.of("status", "1"));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("route"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("公交解析 - transits 为空 - 应失败不得越界")
    void parseTransit_emptyTransits_shouldFail() {
        RouteResponse resp = routeService.parseAmapTransitResponse(
                Map.of("status", "1", "route", Map.of("transits", List.of())));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("transits"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("公交解析 - 正常响应 - 应成功")
    void parseTransit_normalResponse_shouldSucceed() {
        RouteResponse resp = routeService.parseAmapTransitResponse(
                Map.of("status", "1", "route", Map.of("transits", List.of(
                        Map.of("distance", "8000", "duration", "2400")))));
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals(8000.0, resp.getDistance());
    }

    // ==================== GeocodeService.parseAmapGeocodeResponse ====================

    @Test
    @DisplayName("高德地理编码 - 响应为 null - 应失败不得 NPE")
    void parseAmapGeocode_nullResponse_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(null, "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("空响应"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - status!=1 且无 info - 应兜底 UNKNOWN_ERROR 不得 NPE")
    void parseAmapGeocode_errorWithoutInfo_shouldFallbackToUnknown() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(Map.of("status", "0"), "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("UNKNOWN_ERROR"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - geocodes 为空 - 应返回未找到")
    void parseAmapGeocode_emptyGeocodes_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(
                Map.of("status", "1", "geocodes", List.of()), "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("未找到"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - location 字段缺失 - 应失败不得 NPE")
    void parseAmapGeocode_missingLocation_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(
                Map.of("status", "1", "geocodes", List.of(Map.of("formatted_address", "某处"))), "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("坐标"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - location 只有一个坐标 - 应失败不得数组越界")
    void parseAmapGeocode_singleCoord_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(
                Map.of("status", "1", "geocodes", List.of(Map.of("location", "120.15"))), "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("坐标"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - location 非数字 - 应失败不得 NumberFormatException")
    void parseAmapGeocode_nonNumericLocation_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(
                Map.of("status", "1", "geocodes", List.of(Map.of("location", "abc,def"))), "西湖");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("坐标"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德地理编码 - 正常响应 - location 是 lng,lat 顺序，不得颠倒")
    void parseAmapGeocode_normalResponse_shouldKeepLngLatOrder() {
        GeocodeResponse resp = geocodeService.parseAmapGeocodeResponse(
                Map.of("status", "1", "geocodes", List.of(
                        Map.of("location", "120.150000,30.250000", "formatted_address", "杭州西湖"))),
                "西湖");
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        // 高德的 location 是 "lng,lat"，解析后 lng 必须取前者、lat 取后者
        assertEquals(120.15, resp.getLng(), 1e-6);
        assertEquals(30.25, resp.getLat(), 1e-6);
    }

    // ==================== GeocodeService.parseBaiduGeocodeResponse ====================

    @Test
    @DisplayName("百度地理编码 - 响应为 null - 应失败不得 NPE")
    void parseBaiduGeocode_nullResponse_shouldFail() {
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(null, "故宫");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("空响应"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("百度地理编码 - status!=0 且无 message - 应兜底 UNKNOWN_ERROR")
    void parseBaiduGeocode_errorWithoutMessage_shouldFallbackToUnknown() {
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(Map.of("status", "1"), "故宫");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("UNKNOWN_ERROR"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("百度地理编码 - status 为数字 0 - 应正常识别为成功状态")
    void parseBaiduGeocode_numericStatus_shouldBeTreatedAsOk() {
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(
                Map.of("status", 0, "result", Map.of(
                        "location", Map.of("lng", 116.397, "lat", 39.909),
                        "formatted_address", "故宫")),
                "故宫");
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals(116.397, resp.getLng(), 1e-6);
        assertEquals(39.909, resp.getLat(), 1e-6);
    }

    @Test
    @DisplayName("百度地理编码 - 缺 result 字段 - 应失败不得 NPE")
    void parseBaiduGeocode_missingResult_shouldFail() {
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(Map.of("status", "0"), "故宫");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("result"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("百度地理编码 - 缺 location 字段 - 应失败不得 NPE")
    void parseBaiduGeocode_missingLocation_shouldFail() {
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(
                Map.of("status", "0", "result", Map.of("formatted_address", "故宫")), "故宫");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("location"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("百度地理编码 - lng/lat 非数字 - 应失败不得强转异常")
    void parseBaiduGeocode_nonNumericCoords_shouldFail() {
        Map<String, Object> location = new HashMap<>();
        location.put("lng", "未知");
        location.put("lat", "未知");
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(
                Map.of("status", "0", "result", Map.of("location", location)), "故宫");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("坐标"), "实际: " + resp.getErrorMessage());
    }

    // ==================== 逆地理编码 ====================

    @Test
    @DisplayName("高德逆地理编码 - 响应为 null - 应失败不得 NPE")
    void parseAmapRegeocode_nullResponse_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapRegeocodeResponse(null);
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("空响应"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德逆地理编码 - status!=1 且无 info - 应兜底 UNKNOWN_ERROR")
    void parseAmapRegeocode_errorWithoutInfo_shouldFallbackToUnknown() {
        GeocodeResponse resp = geocodeService.parseAmapRegeocodeResponse(Map.of("status", "0"));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("UNKNOWN_ERROR"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德逆地理编码 - 缺 regeocode 字段 - 应失败不得 NPE")
    void parseAmapRegeocode_missingRegeocode_shouldFail() {
        GeocodeResponse resp = geocodeService.parseAmapRegeocodeResponse(Map.of("status", "1"));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("regeocode"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("高德逆地理编码 - 缺 addressComponent - 不应抛异常，省市可为 null")
    void parseAmapRegeocode_missingAddressComponent_shouldNotThrow() {
        GeocodeResponse resp = geocodeService.parseAmapRegeocodeResponse(
                Map.of("status", "1", "regeocode", Map.of("formatted_address", "杭州市西湖区")));
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertNull(resp.getProvince());
        assertNull(resp.getCity());
        assertNull(resp.getDistrict());
    }

    @Test
    @DisplayName("高德逆地理编码 - 省/市/区必须各就各位，不得整体错位一位")
    void parseAmapRegeocode_fields_shouldNotBeShifted() {
        // ISSUE-045 附带发现的缺陷：这里原来多传了一个空的 location 实参，
        // 匹配上「无 location」的 10 参重载，导致 province 永远是空串、
        // city 收到省、district 收到市、区被塞进 poiType 后丢失。
        GeocodeResponse resp = geocodeService.parseAmapRegeocodeResponse(
                Map.of("status", "1", "regeocode", Map.of(
                        "formatted_address", "浙江省杭州市西湖区某路",
                        "addressComponent", Map.of(
                                "province", "浙江省", "city", "杭州市", "district", "西湖区"))));
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals("浙江省", resp.getProvince());
        assertEquals("杭州市", resp.getCity());
        assertEquals("西湖区", resp.getDistrict());
    }

    @Test
    @DisplayName("百度逆地理编码 - 省/市/区必须各就各位")
    void parseBaiduRegeocode_fields_shouldNotBeShifted() {
        GeocodeResponse resp = geocodeService.parseBaiduRegeocodeResponse(
                Map.of("status", "0", "result", Map.of(
                        "formatted_address", "北京市东城区某街",
                        "province", "北京市", "city", "北京市", "district", "东城区")));
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals("北京市", resp.getProvince());
        assertEquals("北京市", resp.getCity());
        assertEquals("东城区", resp.getDistrict());
    }

    @Test
    @DisplayName("百度地理编码 - 经纬度不得颠倒，province 不得被 WKT 串占据")
    void parseBaiduGeocode_fields_shouldNotBeShifted() {
        // 百度返回 lng=116.397 / lat=39.909；解析后 lat 必须是纬度、lng 必须是经度
        GeocodeResponse resp = geocodeService.parseBaiduGeocodeResponse(
                Map.of("status", "0", "result", Map.of(
                        "location", Map.of("lng", 116.397, "lat", 39.909),
                        "formatted_address", "北京市东城区故宫",
                        "province", "北京市", "city", "北京市", "district", "东城区")),
                "故宫");
        assertTrue(resp.isSuccess(), "实际: " + resp.getErrorMessage());
        assertEquals(39.909, resp.getLat(), 1e-6);
        assertEquals(116.397, resp.getLng(), 1e-6);
        assertEquals("北京市", resp.getProvince(), "province 不应是 WKT 串或空串");
        assertEquals("北京市", resp.getCity());
        assertEquals("东城区", resp.getDistrict());
    }

    @Test
    @DisplayName("百度逆地理编码 - 响应为 null - 应失败不得 NPE")
    void parseBaiduRegeocode_nullResponse_shouldFail() {
        GeocodeResponse resp = geocodeService.parseBaiduRegeocodeResponse(null);
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("空响应"), "实际: " + resp.getErrorMessage());
    }

    @Test
    @DisplayName("百度逆地理编码 - 缺 result 字段 - 应失败不得 NPE")
    void parseBaiduRegeocode_missingResult_shouldFail() {
        GeocodeResponse resp = geocodeService.parseBaiduRegeocodeResponse(Map.of("status", "0"));
        assertFalse(resp.isSuccess());
        assertTrue(resp.getErrorMessage().contains("result"), "实际: " + resp.getErrorMessage());
    }
}
