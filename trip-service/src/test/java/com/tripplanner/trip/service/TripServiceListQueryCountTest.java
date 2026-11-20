package com.tripplanner.trip.service;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.dto.response.TripListResponse;
import com.tripplanner.trip.dto.response.TripResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ISSUE-043（1.38.43）守卫：行程列表不得对每条行程各查一次版本（N+1）。
 *
 * <p>修复前 {@code listTrips} / {@code listPublicTrips} 走到 {@code toResponse → enrichListMeta}
 * 时，对每条行程执行一次 {@code versionRepository.findById(currentVersionId)} 并整行取出
 * （含 activities / routes / conflicts / solver_meta 等大 JSON 列）后全量反序列化。
 * size=20 就是 1 + 20 次查询与 20 次大 JSON 解析；而 {@code /api/trips/public} 免登录可达，
 * 这个 N+1 可以被匿名请求直接放大。</p>
 *
 * <p>这里用 Mockito 直接数 repository 的调用次数 —— 断言的是"查询次数"这个事实本身，
 * 而不是某个实现细节；同时校验批量映射后的字段没有串味。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceListQueryCountTest {

    @Mock
    private TripRepository tripRepository;

    @Mock
    private TripVersionRepository versionRepository;

    @Mock
    private TripVersionService versionService;

    @Mock
    private AuthUserClient authUserClient;

    @Mock
    private TripShareService tripShareService;

    private TripService service;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new TripService(
                tripRepository, versionRepository,
                null, versionService, null,
                new JsonUtils(mapper), mapper,
                null, null,
                authUserClient, tripShareService);
    }

    // ---------- 测试数据构造 ----------

    private Trip trip(String id, String versionId) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId("u1");
        trip.setTitle("成都三日游 " + id);
        trip.setRawInput("想看熊猫");
        trip.setParsedInput("{}");
        trip.setPreferences("{}");
        trip.setStatus("completed");
        trip.setIsPublic(true);
        trip.setViewCount(0);
        trip.setCurrentVersionId(versionId);
        return trip;
    }

    private TripVersion version(String id, String statsJson, String activitiesJson) {
        TripVersion v = new TripVersion();
        v.setId(id);
        v.setTripId("t" + id);
        v.setStats(statsJson);
        v.setActivities(activitiesJson);
        return v;
    }

    private String stats(String city, Integer totalActivities) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        if (city != null) m.put("city", city);
        if (totalActivities != null) m.put("totalActivities", totalActivities);
        return mapper.writeValueAsString(m);
    }

    private String activities(String... poiNames) throws Exception {
        List<Map<String, Object>> acts = new ArrayList<>();
        int i = 0;
        for (String name : poiNames) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("poi_name", name);
            a.put("activity_type", "visit");
            a.put("day", ++i);
            acts.add(a);
        }
        return mapper.writeValueAsString(acts);
    }

    /** 造 n 条行程 + n 个版本，并 stub 好 repository */
    private List<Trip> tripsWithVersions(int n) throws Exception {
        List<Trip> trips = new ArrayList<>();
        List<TripVersion> versions = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            trips.add(trip("t" + i, "v" + i));
            versions.add(version("v" + i, stats("成都", 12), activities("宽窄巷子", "锦里", "武侯祠")));
        }
        when(tripRepository.searchTrips("u1", null, null, 0, n)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn((long) n);
        when(versionRepository.selectList(any())).thenReturn(versions);
        return trips;
    }

    // ---------- 1) 列表路径不再 N+1 ----------

    @Test
    @DisplayName("listTrips - 20 条行程 - 版本只批量查 1 次，绝不逐条 findById")
    void listTrips_twentyTrips_shouldBatchLoadVersionsOnce() throws Exception {
        tripsWithVersions(20);

        TripListResponse resp = service.listTrips("u1", 1, 20, null, null);

        assertEquals(20, resp.getItems().size());
        verify(versionRepository, times(1)).selectList(any());
        verify(versionRepository, never()).findById(anyString());
    }

    @Test
    @DisplayName("listPublicTrips - 20 条公开行程 - 同样只批量查 1 次（免登录接口，放大面最大）")
    void listPublicTrips_twentyTrips_shouldBatchLoadVersionsOnce() throws Exception {
        List<Trip> trips = tripsWithVersions(20);
        when(tripRepository.findPublicTrips(0, 20)).thenReturn(trips);
        when(tripRepository.countPublicTrips()).thenReturn(20L);

        TripListResponse resp = service.listPublicTrips(1, 20, null);

        assertEquals(20, resp.getItems().size());
        verify(versionRepository, times(1)).selectList(any());
        verify(versionRepository, never()).findById(anyString());
    }

    @Test
    @DisplayName("批量加载 - 结果按 versionId 正确映射 - 城市/活动数/地标不串味")
    void batchLoad_shouldMapMetaPerTrip() throws Exception {
        List<Trip> trips = List.of(trip("t1", "v1"), trip("t2", "v2"));
        when(tripRepository.searchTrips("u1", null, null, 0, 2)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(2L);
        when(versionRepository.selectList(any())).thenReturn(List.of(
                version("v1", stats("成都", 5), activities("宽窄巷子", "锦里")),
                version("v2", stats("西安", 9), activities("兵马俑", "大雁塔", "回民街"))));

        TripListResponse resp = service.listTrips("u1", 1, 2, null, null);

        TripResponse first = resp.getItems().get(0);
        TripResponse second = resp.getItems().get(1);
        assertEquals("成都", first.getCity());
        assertEquals(5, first.getActivityCount());
        assertEquals(List.of("宽窄巷子", "锦里"), first.getLandmarks());

        assertEquals("西安", second.getCity());
        assertEquals(9, second.getActivityCount());
        assertEquals(List.of("兵马俑", "大雁塔", "回民街"), second.getLandmarks());
    }

    @Test
    @DisplayName("批量加载 - 多条行程共享同一版本 - in 列表去重且只查一次")
    void batchLoad_sharedVersion_shouldDedupeIds() throws Exception {
        List<Trip> trips = List.of(trip("t1", "v1"), trip("t2", "v1"), trip("t3", "v1"));
        when(tripRepository.searchTrips("u1", null, null, 0, 3)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(3L);
        when(versionRepository.selectList(any()))
                .thenReturn(List.of(version("v1", stats("成都", 7), activities("锦里"))));

        TripListResponse resp = service.listTrips("u1", 1, 3, null, null);

        // 三条行程都拿到了同一版本的元信息
        assertTrue(resp.getItems().stream().allMatch(i -> "成都".equals(i.getCity())),
                "共享版本的行程应都拿到同一份元信息");
        assertTrue(resp.getItems().stream().allMatch(i -> i.getActivityCount() == 7));

        verify(versionRepository, times(1)).selectList(any());
        verify(versionRepository, never()).findById(anyString());

        // in 条件里的参数个数应为去重后的 1 个
        ArgumentCaptor<QueryWrapper<TripVersion>> captor =
                ArgumentCaptor.forClass(QueryWrapper.class);
        verify(versionRepository).selectList(captor.capture());
        QueryWrapper<TripVersion> wrapper = captor.getValue();
        assertNotNull(wrapper, "批量查询必须带条件 wrapper");
        assertTrue(wrapper.getSqlSegment().toUpperCase().contains("IN"),
                "批量查询必须用 where id in (...)，实际 SQL 段：" + wrapper.getSqlSegment());
        assertEquals(1, wrapper.getParamNameValuePairs().size(),
                "3 条行程共享 1 个版本时，in 参数应去重为 1 个，实际：" + wrapper.getParamNameValuePairs());
    }

    @Test
    @DisplayName("批量查询失败 - 回退逐条查询 - 列表照样返回（fail-open，不能整体报错）")
    void batchLoad_failure_shouldFallbackToPerTripQuery() throws Exception {
        List<Trip> trips = tripsWithVersions(5);
        when(versionRepository.selectList(any())).thenThrow(new RuntimeException("connection refused"));
        for (int i = 1; i <= 5; i++) {
            when(versionRepository.findById("v" + i))
                    .thenReturn(version("v" + i, stats("成都", 3), activities("锦里")));
        }

        TripListResponse resp = service.listTrips("u1", 1, 5, null, null);

        assertEquals(5, resp.getItems().size(), "批量失败不应影响列表结果");
        assertTrue(resp.getItems().stream().allMatch(i -> "成都".equals(i.getCity())),
                "回退逐条查询后元信息仍应填充");
        verify(versionRepository, times(5)).findById(anyString());
    }

    // ---------- 2) 详情路径不再重复查同一行 ----------

    @Test
    @DisplayName("getTrip - 单次详情请求 - 同一版本只查 1 次（原先 enrichListMeta 查过后再查一遍）")
    void getTrip_shouldQueryVersionOnlyOnce() throws Exception {
        Trip t = trip("t1", "v1");
        when(tripRepository.selectById("t1")).thenReturn(t);
        when(versionRepository.findById("v1"))
                .thenReturn(version("v1", stats("成都", 8), activities("宽窄巷子", "锦里")));

        TripResponse resp = service.getTrip("u1", "t1");

        assertEquals("成都", resp.getCity());
        assertEquals(8, resp.getActivityCount());
        verify(versionRepository, times(1)).findById("v1");
        verify(versionRepository, never()).selectList(any());
    }

    // ---------- 3) 摘要字段：能不算就不算 ----------

    @Test
    @DisplayName("活动数 - stats 有 totalActivities - 不再反序列化 activities 大 JSON")
    void activityCount_shouldPreferStats() throws Exception {
        List<Trip> trips = List.of(trip("t1", "v1"));
        when(tripRepository.searchTrips("u1", null, null, 0, 1)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(1L);
        // activities 故意给 null：若还去解析它，活动数会变成 0
        when(versionRepository.selectList(any()))
                .thenReturn(List.of(version("v1", stats("成都", 12), null)));

        TripListResponse resp = service.listTrips("u1", 1, 1, null, null);

        assertEquals(12, resp.getItems().get(0).getActivityCount(),
                "活动数应直接取 stats.totalActivities，不该依赖 activities 是否可解析");
    }

    @Test
    @DisplayName("活动数 - stats 缺 totalActivities - 回退按 activities 长度实算")
    void activityCount_shouldFallbackToActivitiesSize() throws Exception {
        List<Trip> trips = List.of(trip("t1", "v1"));
        when(tripRepository.searchTrips("u1", null, null, 0, 1)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(1L);
        when(versionRepository.selectList(any()))
                .thenReturn(List.of(version("v1", stats("成都", null),
                        activities("宽窄巷子", "锦里", "武侯祠", "杜甫草堂"))));

        TripListResponse resp = service.listTrips("u1", 1, 1, null, null);

        assertEquals(4, resp.getItems().get(0).getActivityCount());
        assertEquals(4, resp.getItems().get(0).getLandmarks().size());
    }

    @Test
    @DisplayName("超大行程 - activities 超过 512KB - 跳过解析，列表不被单条行程拖垮")
    void oversizedActivities_shouldSkipParsing() throws Exception {
        List<Trip> trips = List.of(trip("t1", "v1"));
        when(tripRepository.searchTrips("u1", null, null, 0, 1)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(1L);
        String huge = "[\"" + "x".repeat(600 * 1024) + "\"]";
        when(versionRepository.selectList(any()))
                .thenReturn(List.of(version("v1", stats("成都", 30), huge)));

        TripListResponse resp = service.listTrips("u1", 1, 1, null, null);

        // 活动数仍来自 stats；地标放弃解析（列表卡片不需要为此付出整页变慢的代价）
        assertEquals(30, resp.getItems().get(0).getActivityCount());
        assertTrue(resp.getItems().get(0).getLandmarks().isEmpty(),
                "超过上限的 activities 不应被解析");
    }

    // ---------- 4) 不该查的时候一次都不查 ----------

    @Test
    @DisplayName("无当前版本的行程 - 不发起任何版本查询")
    void tripsWithoutVersion_shouldNotQueryVersions() throws Exception {
        List<Trip> trips = List.of(trip("t1", null), trip("t2", "  "));
        when(tripRepository.searchTrips("u1", null, null, 0, 2)).thenReturn(trips);
        when(tripRepository.countTrips("u1", null, null)).thenReturn(2L);

        TripListResponse resp = service.listTrips("u1", 1, 2, null, null);

        assertEquals(2, resp.getItems().size());
        verify(versionRepository, never()).selectList(any());
        verify(versionRepository, never()).findById(anyString());
    }

    @Test
    @DisplayName("空列表 - 不发起任何版本查询")
    void emptyList_shouldNotQueryVersions() {
        when(tripRepository.searchTrips("u1", null, null, 0, 20)).thenReturn(List.of());
        when(tripRepository.countTrips("u1", null, null)).thenReturn(0L);

        TripListResponse resp = service.listTrips("u1", 1, 20, null, null);

        assertTrue(resp.getItems().isEmpty());
        verify(versionRepository, never()).selectList(any());
        verify(versionRepository, never()).findById(anyString());
    }

    // ---------- 5) 列名对账：手写列名不能与实体漂移 ----------

    @Test
    @DisplayName("批量加载 - select 的列名与 TripVersion 实体声明一致（漂移后列表会静默拿到一堆 null）")
    void batchLoad_selectColumns_shouldMatchEntityDeclaration() throws Exception {
        assertEquals("id", columnNameOf("id"), "id 列的数据库列名与常量不一致");
        assertEquals("stats", columnNameOf("stats"), "stats 列的数据库列名与常量不一致");
        assertEquals("activities", columnNameOf("activities"), "activities 列的数据库列名与常量不一致");
    }

    /** 取实体字段上声明的真实列名：@TableField.value / @TableId.value，缺省则回落到字段名 */
    private static String columnNameOf(String fieldName) throws Exception {
        Field field = TripVersion.class.getDeclaredField(fieldName);
        TableField tf = field.getAnnotation(TableField.class);
        if (tf != null && !tf.value().isBlank()) {
            return tf.value();
        }
        TableId ti = field.getAnnotation(TableId.class);
        if (ti != null && !ti.value().isBlank()) {
            return ti.value();
        }
        return fieldName;
    }
}
