package com.tripplanner.plan.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 地点推荐兜底链守卫（v1.42.0 功能 2A）。
 *
 * <h3>为什么三级都要测</h3>
 * 高德接口有 3 秒超时降级，返回空列表是<b>常态</b>。只有一级的话，
 * 高德一抖用户就什么都看不到 —— 这个功能等于不可用。
 * 所以断言重点是"前一级空了，后一级真的能顶上"。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlaceRecommendServiceTest {

    @Mock
    private PoiSearchService poiSearchService;

    private PlaceRecommendService service;

    @BeforeEach
    void setUp() {
        service = new PlaceRecommendService(poiSearchService);
    }

    @Test
    @DisplayName("TC-01 关键词命中：直接用高德结果，标注来源 amap")
    void keywordHitUsesAmap() {
        when(poiSearchService.searchByCategory("咖啡馆", "北京", 8))
                .thenReturn(List.of(poi("老舍茶馆咖啡", "咖啡馆", 4.6)));

        Map<String, Object> out = service.recommend(req("咖啡馆", "北京", null));

        assertEquals("amap", out.get("source"), "高德命中的要如实标注来源");
        assertEquals(1, sizeOf(out.get("candidates")));
        Map<String, Object> first = first(out);
        assertEquals("老舍茶馆咖啡", first.get("name"));
        assertEquals(4.6, ((Number) first.get("rating")).doubleValue());
    }

    @Test
    @DisplayName("TC-02 高德关键词空：退到该城多元热门，不会两手空空")
    void emptyKeywordFallsBackToDiverse() {
        when(poiSearchService.searchByCategory(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(poiSearchService.searchCityDiverse("北京", 8))
                .thenReturn(List.of(poi("故宫", "景点", 4.8), poi("颐和园", "景点", 4.7)));

        Map<String, Object> out = service.recommend(req("咖啡馆", "北京", null));

        assertEquals("amap", out.get("source"), "第二级也来自高德");
        assertEquals(2, sizeOf(out.get("candidates")), "关键词没结果时要能顶上: " + out);
        // 要咖啡馆却给了天坛，必须如实说明"这些不是照你偏好挑的"
        assertTrue(String.valueOf(out.get("notice")).contains("没找到正好对得上"),
                "通用推荐要说明不是照着偏好挑的: " + out.get("notice"));
    }

    @Test
    @DisplayName("TC-03 高德全空（超时降级）：用内置地标兜底，标注来源 builtin")
    void allAmapEmptyFallsBackToBuiltin() {
        when(poiSearchService.searchByCategory(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(poiSearchService.searchCityDiverse(anyString(), anyInt())).thenReturn(List.of());

        Map<String, Object> out = service.recommend(req("咖啡馆", "北京", null));

        assertEquals("builtin", out.get("source"), "离线兜底要如实标注，前端可提示用户");
        assertTrue(sizeOf(out.get("candidates")) > 0, "高德全空时内置地标必须顶上: " + out);
        assertNotNull(out.get("notice"), "兜底来源要告诉用户");
    }

    @Test
    @DisplayName("TC-04 检索抛异常：按空结果处理，不把推荐失败冒泡成 500")
    void searchExceptionIsSwallowed() {
        when(poiSearchService.searchByCategory(anyString(), anyString(), anyInt()))
                .thenThrow(new RuntimeException("高德超时"));
        when(poiSearchService.searchCityDiverse(anyString(), anyInt())).thenReturn(List.of());

        Map<String, Object> out = service.recommend(req("咖啡馆", "北京", null));

        assertNotNull(out.get("candidates"), "异常也不能让整个结果消失");
        // 内置地标顶上，所以最终仍有候选
        assertTrue(sizeOf(out.get("candidates")) > 0, "异常后应降级到内置兜底: " + out);
    }

    @Test
    @DisplayName("TC-05 行程里已有的地点不进候选")
    void existingPlacesAreExcluded() {
        // 「景点」会被归一化成「旅游景点」再送检索，桩要按归一化后的关键词写
        when(poiSearchService.searchByCategory("旅游景点", "北京", 8))
                .thenReturn(List.of(poi("故宫博物院", "景点", 4.8), poi("颐和园", "景点", 4.7)));

        // exclude 传的是行程里现成的活动名
        Map<String, Object> out = service.recommend(req("景点", "北京", List.of("故宫博物院")));

        assertEquals(1, sizeOf(out.get("candidates")), "行程里已有的不应再推荐: " + out);
        assertEquals("颐和园", first(out).get("name"));
    }

    @Test
    @DisplayName("TC-05b 同名变体（大小写/空格）也能识别为已有")
    void existingPlacesMatchedAfterNormalization() {
        when(poiSearchService.searchByCategory("旅游景点", "北京", 8))
                .thenReturn(List.of(poi(" Gugong ", "景点", 4.8), poi("颐和园", "景点", 4.7)));

        Map<String, Object> out = service.recommend(req("景点", "北京", List.of("gugong")));

        assertEquals(1, sizeOf(out.get("candidates")), "归一化后同名应被排除: " + out);
        assertEquals("颐和园", first(out).get("name"));
    }

    @Test
    @DisplayName("TC-06 说不出类别词：从原话里抽，抽不出就退城市通用推荐")
    void noCategoryFallsBackToCityWide() {
        when(poiSearchService.searchByCategory(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(poiSearchService.searchCityDiverse("北京", 8))
                .thenReturn(List.of(poi("南锣鼓巷", "步行街", 4.5)));

        Map<String, Object> out = service.recommend(req("第二天加个安静的地方", "北京", null));

        assertEquals(1, sizeOf(out.get("candidates")), "抽不出类别也要给得出东西: " + out);
        assertTrue(String.valueOf(out.get("notice")).contains("没太听出"),
                "要如实说'没太听出具体偏好': " + out.get("notice"));
    }

    @Test
    @DisplayName("TC-07 limit 边界：不给按默认，超过上限按上限")
    void limitIsClamped() {
        when(poiSearchService.searchByCategory(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(poiSearchService.searchCityDiverse(anyString(), anyInt())).thenReturn(List.of());

        assertEquals(5, sizeOf(service.recommend(req("咖啡馆", "北京", null)).get("candidates")),
                "不传 limit 时默认 5 条（内置兜底条数可能不足，取较小者）");
        Map<String, Object> many = service.recommend(reqWithLimit("咖啡馆", "北京", 999));
        assertTrue(sizeOf(many.get("candidates")) <= 10, "最多 10 条: " + many);
    }

    @Test
    @DisplayName("TC-08 类别词归一化：咖啡厅/咖啡 都搜「咖啡馆」")
    void categoryKeywordIsNormalized() {
        when(poiSearchService.searchByCategory("咖啡馆", "北京", 8)).thenReturn(List.of());

        service.recommend(req("加个咖啡厅", "北京", null));
        service.recommend(req("想喝咖啡", "北京", null));

        org.mockito.Mockito.verify(poiSearchService, org.mockito.Mockito.times(2))
                .searchByCategory("咖啡馆", "北京", 8);
    }

    // ------------------------------------------------------------------ helper

    private com.tripplanner.plan.dto.request.PlaceRecommendRequest req(String query, String city, List<String> exclude) {
        com.tripplanner.plan.dto.request.PlaceRecommendRequest r = new com.tripplanner.plan.dto.request.PlaceRecommendRequest();
        r.setQuery(query);
        r.setCity(city);
        r.setExclude(exclude);
        return r;
    }

    private com.tripplanner.plan.dto.request.PlaceRecommendRequest reqWithLimit(String query, String city, int limit) {
        com.tripplanner.plan.dto.request.PlaceRecommendRequest r = new com.tripplanner.plan.dto.request.PlaceRecommendRequest();
        r.setQuery(query);
        r.setCity(city);
        r.setLimit(limit);
        return r;
    }

    private static Map<String, Object> poi(String name, String type, double rating) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("type", type);
        m.put("rating", rating);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static int sizeOf(Object candidates) {
        return candidates instanceof List<?> l ? l.size() : -1;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> first(Map<String, Object> out) {
        List<Map<String, Object>> list = (List<Map<String, Object>>) out.get("candidates");
        assertFalse(list.isEmpty(), "候选不应为空: " + out);
        return list.get(0);
    }
}
