package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanMapClient;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AssistantInsightServiceTest {

    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private PlanMapClient planMapClient;

    private AssistantInsightService service;
    private JsonUtils jsonUtils;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        jsonUtils = new JsonUtils(mapper);
        service = new AssistantInsightService(versionRepository, planMapClient, jsonUtils);
    }

    @Test
    @DisplayName("TC-01 对比最近两个版本：默认取最新两版并给出增删改")
    void compareLatestTwoVersions() {
        TripVersion v1 = version(1, List.of(
                act(1, 1, "西湖", "sight", 120, 30, "walk"),
                act(1, 3, "午餐", "meal", 60, 10, "walk")));
        TripVersion v2 = version(2, List.of(
                act(1, 1, "西湖", "sight", 150, 30, "walk"),
                act(1, 2, "灵隐寺", "sight", 90, 20, "drive"),
                act(1, 3, "午餐", "meal", 60, 10, "walk")));
        when(versionRepository.findByTripId("t1", 0, 50)).thenReturn(List.of(v2, v1));

        Map<String, Object> out = service.tryAnswer(trip(), "对比最近两个版本", List.of(), "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("version_compare");
        assertThat(out.get("leftVersionNum")).isEqualTo(1);
        assertThat(out.get("rightVersionNum")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) out.get("summary");
        assertThat(summary.get("added")).isEqualTo(1);
        assertThat(summary.get("removed")).isEqualTo(0);
        assertThat(summary.get("changed")).isEqualTo(1);
        assertThat(summary.get("kept")).isEqualTo(1);
        assertThat(summary.get("leftVisitMin")).isEqualTo(180);
        assertThat(summary.get("rightVisitMin")).isEqualTo(300);
        assertThat(String.valueOf(out.get("reply"))).contains("v1", "v2", "灵隐寺");
    }

    @Test
    @DisplayName("TC-02 显式版本号：按用户指定的 v1 和 v2 对比")
    void compareExplicitVersions() {
        when(versionRepository.findByTripId("t1", 0, 50)).thenReturn(List.of(
                version(1, List.of(act(1, 1, "西湖", "sight", 120, 20, "walk"))),
                version(2, List.of(act(1, 1, "西湖", "sight", 120, 20, "walk")))));

        Map<String, Object> out = service.tryAnswer(trip(), "对比 v1 和 v2", List.of(), "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("version_compare");
        assertThat(out.get("leftVersionNum")).isEqualTo(1);
        assertThat(out.get("rightVersionNum")).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-03 只有一个版本：明确告知无法对比")
    void compareWithOnlyOneVersion() {
        when(versionRepository.findByTripId("t1", 0, 50))
                .thenReturn(List.of(version(1, List.of(act(1, 1, "西湖", "sight", 120, 20, "walk")))));

        Map<String, Object> out = service.tryAnswer(trip(), "对比一下版本", List.of(), "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("canCompare")).isEqualTo(false);
        assertThat(String.valueOf(out.get("reply"))).contains("至少需要两个版本");
    }

    @Test
    @DisplayName("TC-04 版本列表：按版本号倒序列出")
    void listVersions() {
        when(versionRepository.findByTripId("t1", 0, 50)).thenReturn(List.of(
                version(1, List.of(act(1, 1, "西湖", "sight", 120, 20, "walk"))),
                version(2, List.of(act(1, 1, "西湖", "sight", 120, 20, "walk")))));

        Map<String, Object> out = service.tryAnswer(trip(), "有哪些版本", List.of(), "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("version_list");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> versions = (List<Map<String, Object>>) out.get("versions");
        assertThat(versions).hasSize(2);
        assertThat(versions.get(0).get("versionNum")).isEqualTo(2);
        assertThat(versions.get(0).get("latest")).isEqualTo(true);
    }

    @Test
    @DisplayName("TC-05 第 N 天交通：按已落库时长合计")
    void dayTransportDuration() {
        List<Map<String, Object>> acts = List.of(
                act(2, 1, "西湖", "sight", 120, 15, "walk"),
                act(2, 2, "灵隐寺", "sight", 90, 20, "drive"),
                act(2, 3, "晚餐", "meal", 60, 0, "walk"),
                act(1, 1, "博物馆", "sight", 90, 99, "walk"));

        Map<String, Object> out = service.tryAnswer(trip(), "第二天交通要多久", acts, "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("transport");
        @SuppressWarnings("unchecked")
        Map<String, Object> transport = (Map<String, Object>) out.get("transport");
        assertThat(transport.get("scope")).isEqualTo("day");
        assertThat(transport.get("day")).isEqualTo(2);
        assertThat(transport.get("totalMin")).isEqualTo(35);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> legs = (List<Map<String, Object>>) transport.get("legs");
        assertThat(legs).hasSize(2);
        assertThat(String.valueOf(out.get("reply"))).contains("35", "西湖", "灵隐寺");
    }

    @Test
    @DisplayName("TC-06 两地交通：指定打车时只算驾车并采用真实路线")
    void pointToPointDrive() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 0, "walk", 30.0, 120.0),
                act(1, 2, "灵隐寺", "sight", 90, 0, "walk", 30.1, 120.1));
        when(planMapClient.route(anyMap())).thenReturn(ApiResponse.success(Map.of(
                "success", true, "duration", 900, "distance", 5000, "cost", 18)));

        Map<String, Object> out = service.tryAnswer(trip(), "从西湖到灵隐寺打车要多久", acts, "杭州");

        assertThat(out).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> transport = (Map<String, Object>) out.get("transport");
        assertThat(transport.get("scope")).isEqualTo("route");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> modes = (List<Map<String, Object>>) transport.get("modes");
        assertThat(modes).hasSize(1);
        assertThat(modes.get(0).get("mode")).isEqualTo("drive");
        assertThat(modes.get(0).get("durationMin")).isEqualTo(15);
        assertThat(modes.get(0).get("distanceKm")).isEqualTo(5.0);
        assertThat(modes.get(0).get("estimated")).isEqualTo(false);
    }

    @Test
    @DisplayName("TC-07 路线接口失败：回退直线估算并标注估算")
    void pointToPointFallsBackToEstimate() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 0, "walk", 30.0, 120.0),
                act(1, 2, "灵隐寺", "sight", 90, 0, "walk", 30.1, 120.1));
        when(planMapClient.route(anyMap())).thenReturn(ApiResponse.success(Map.of("success", false)));

        Map<String, Object> out = service.tryAnswer(trip(), "从西湖到灵隐寺怎么走", acts, "杭州");

        assertThat(out).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> transport = (Map<String, Object>) out.get("transport");
        assertThat(transport.get("estimated")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> modes = (List<Map<String, Object>>) transport.get("modes");
        assertThat(modes).hasSize(4);
        assertThat(String.valueOf(out.get("reply"))).contains("估算");
    }

    @Test
    @DisplayName("TC-07b 部分方式失败：仅标注估算，不宣称地图服务全部不可用")
    void pointToPointPartiallyEstimated() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 0, "walk", 30.0, 120.0),
                act(1, 2, "灵隐寺", "sight", 90, 0, "walk", 30.1, 120.1));
        when(planMapClient.route(anyMap())).thenAnswer(inv -> {
            Map<?, ?> body = inv.getArgument(0);
            if ("drive".equals(body.get("mode"))) {
                return ApiResponse.success(Map.of(
                        "success", true, "duration", 900, "distance", 5000));
            }
            return ApiResponse.success(Map.of("success", false));
        });

        Map<String, Object> out = service.tryAnswer(trip(), "从西湖到灵隐寺怎么走", acts, "杭州");

        assertThat(out).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> transport = (Map<String, Object>) out.get("transport");
        assertThat(transport.get("estimated")).isEqualTo(true);
        assertThat(String.valueOf(out.get("reply")))
                .contains("部分方式")
                .doesNotContain("地图服务暂时不可用");
    }

    @Test
    @DisplayName("TC-08 非版本/交通问题：交回对话助手")
    void unrelatedMessageReturnsNull() {
        Map<String, Object> out = service.tryAnswer(trip(), "你好，推荐一个博物馆", List.of(), "杭州");
        assertThat(out).isNull();
    }

    @Test
    @DisplayName("TC-09 第 N 天怎么安排：按天汇总活动与时长")
    void daySummary() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 30, "walk"),
                act(1, 2, "午餐", "meal", 60, 0, "walk"),
                act(2, 1, "灵隐寺", "sight", 90, 0, "transit"));

        Map<String, Object> out = service.tryAnswer(trip(), "第二天怎么安排", acts, "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("day_summary");
        assertThat(out.get("day")).isEqualTo(2);
        assertThat(out.get("activityCount")).isEqualTo(1);
        assertThat(out.get("visitMin")).isEqualTo(90);
        assertThat(String.valueOf(out.get("reply"))).contains("灵隐寺", "1 项活动");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("activities");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("name")).isEqualTo("灵隐寺");
    }

    @Test
    @DisplayName("TC-10 行程总览：按天给出数量/游览/交通")
    void tripOverview() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 30, "walk"),
                act(1, 2, "午餐", "meal", 60, 0, "walk"),
                act(2, 1, "灵隐寺", "sight", 90, 0, "transit"));

        Map<String, Object> out = service.tryAnswer(trip(), "行程总览", acts, "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("trip_overview");
        assertThat(out.get("dayCount")).isEqualTo(2);
        assertThat(out.get("activityCount")).isEqualTo(3);
        assertThat(out.get("visitMin")).isEqualTo(270);
        assertThat(out.get("travelMin")).isEqualTo(30);
        assertThat(String.valueOf(out.get("reply"))).contains("第1天", "第2天");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> days = (List<Map<String, Object>>) out.get("days");
        assertThat(days).hasSize(2);
        assertThat(days.get(0).get("activityCount")).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-11 哪天最松：按游览+交通合计选出负荷最低的一天")
    void leastLoadedDay() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 30, "walk"),
                act(1, 2, "午餐", "meal", 60, 0, "walk"),
                act(2, 1, "灵隐寺", "sight", 90, 0, "transit"));

        Map<String, Object> out = service.tryAnswer(trip(), "哪天最松", acts, "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("least_loaded_day");
        assertThat(out.get("day")).isEqualTo(2);
        assertThat(out.get("activityCount")).isEqualTo(1);
        assertThat(out.get("loadMin")).isEqualTo(90);
        assertThat(String.valueOf(out.get("reply"))).contains("第2天最松");
    }

    @Test
    @DisplayName("TC-12 「整个行程交通要多久」仍走交通统计，不被总览抢答")
    void transportQuestionNotOverriddenByOverview() {
        List<Map<String, Object>> acts = List.of(
                act(1, 1, "西湖", "sight", 120, 30, "walk"),
                act(2, 1, "灵隐寺", "sight", 90, 0, "transit"));

        Map<String, Object> out = service.tryAnswer(trip(), "整个行程交通要多久", acts, "杭州");

        assertThat(out).isNotNull();
        assertThat(out.get("kind")).isEqualTo("transport");
    }

    @Test
    @DisplayName("TC-13 「第二天安排太赶了」是负荷抱怨：不抢答日程，交给诊断链路")
    void diagnoseComplaintNotAnsweredAsDaySummary() {
        List<Map<String, Object>> acts = List.of(
                act(2, 1, "西湖", "sight", 120, 30, "walk"));

        Map<String, Object> out = service.tryAnswer(trip(), "第二天安排太赶了", acts, "杭州");

        assertThat(out).isNull();
    }

    private Trip trip() {
        Trip trip = new Trip();
        trip.setId("t1");
        trip.setRawInput("杭州 3 日游");
        return trip;
    }

    private TripVersion version(int num, List<Map<String, Object>> acts) {
        TripVersion v = new TripVersion();
        v.setId("v" + num);
        v.setTripId("t1");
        v.setVersionNum(num);
        v.setStatus("completed");
        v.setCreatedAt(LocalDateTime.of(2026, 10, 19, 9, num));
        v.setActivities(jsonUtils.toJson(acts));
        return v;
    }

    private static Map<String, Object> act(int day, int seq, String name, String type,
                                           int durationMin, int travelMin, String mode) {
        return Map.of(
                "day", day,
                "seq", seq,
                "poi_name", name,
                "activity_type", type,
                "duration_min", durationMin,
                "travel_duration_min", travelMin,
                "transport_mode", mode);
    }

    private static Map<String, Object> act(int day, int seq, String name, String type,
                                           int durationMin, int travelMin, String mode,
                                           double lat, double lng) {
        return Map.of(
                "day", day,
                "seq", seq,
                "poi_name", name,
                "activity_type", type,
                "duration_min", durationMin,
                "travel_duration_min", travelMin,
                "transport_mode", mode,
                "lat", lat,
                "lng", lng);
    }
}
