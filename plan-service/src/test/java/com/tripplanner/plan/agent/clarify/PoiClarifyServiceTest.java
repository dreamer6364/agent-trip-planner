package com.tripplanner.plan.agent.clarify;

import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.response.ClarifyCandidate;
import com.tripplanner.plan.dto.response.ClarifyResponse;
import com.tripplanner.plan.service.PoiSearchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-059 / v1.39.0 守卫：澄清服务的编排与降级。
 *
 * <p>最容易退化掉的是"降级"：catch 里打个日志然后返回空面板，功能等于坏了但没人发现。
 * 下面 TC-02 / TC-03 专门盯这条 —— 大模型挂了也必须还有候选。
 */
@DisplayName("模糊需求澄清 · 服务编排与降级")
class PoiClarifyServiceTest {

    private final PoiSearchService poiSearch = mock(PoiSearchService.class);

    private PoiClarifyService newService() {
        PoiClarifyService svc = new PoiClarifyService(poiSearch);
        ReflectionTestUtils.setField(svc, "apiKey", "test-key");
        ReflectionTestUtils.setField(svc, "model", "glm-4.5-flash");
        ReflectionTestUtils.setField(svc, "baseUrl", "http://127.0.0.1:1");
        return svc;
    }

    // ------------------------------------------------------------------ 入参

    @Test
    @DisplayName("TC-01 空描述直接判失败，且返回体不为 null（前端按 success 分支，不需要判空）")
    void blankInputFails() {
        ClarifyRequest req = new ClarifyRequest();
        req.setRawInput("   ");
        req.setCity("杭州");

        ClarifyResponse res = newService().clarify(req);

        assertThat(res).isNotNull();
        assertThat(res.isSuccess()).isFalse();
        assertThat(res.getNotice()).isNotBlank();
    }

    // ------------------------------------------------------------------ 降级

    @Test
    @DisplayName("TC-02 没配 LLM key 时走降级：仍有候选且如实标注 fallback（不能只 log 一下返回空）")
    void fallsBackWhenNoApiKey() {
        PoiClarifyService svc = newService();
        ReflectionTestUtils.setField(svc, "apiKey", "");
        given(poiSearch.searchCityDiverse(eq("杭州"), anyInt()))
                .willReturn(List.of(poi("西湖", 30.24, 120.14), poi("灵隐寺", 30.24, 120.10)));
        given(poiSearch.searchByKeyword(anyString(), eq("杭州"), anyInt()))
                .willReturn(List.of(poi("西湖", 30.24, 120.14)));

        ClarifyResponse res = svc.clarify(request("想去杭州逛逛", "杭州"));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.isFallback()).isTrue();
        assertThat(res.getCandidates()).isNotEmpty();
        assertThat(res.getQuestions()).hasSize(3);
        assertThat(res.getSummary()).isNotBlank();
    }

    @Test
    @DisplayName("TC-03 大模型抛异常不得冒泡：转成降级并保留候选")
    void llmFailureIsContained() {
        PoiClarifyService svc = new PoiClarifyService(poiSearch) {
            @Override
            ClarifyResponse callLlm(ClarifyRequest request, int round, int limit) {
                throw new IllegalStateException("连接被重置");
            }
        };
        ReflectionTestUtils.setField(svc, "apiKey", "test-key");
        given(poiSearch.searchCityDiverse(eq("苏州"), anyInt()))
                .willReturn(List.of(poi("拙政园", 31.32, 120.63)));
        given(poiSearch.searchByKeyword(anyString(), eq("苏州"), anyInt()))
                .willReturn(List.of(poi("拙政园", 31.32, 120.63)));

        ClarifyResponse res = svc.clarify(request("苏州园林", "苏州"));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.isFallback()).isTrue();
        assertThat(res.getNotice()).contains("IllegalStateException");
        assertThat(res.getCandidates()).extracting(ClarifyCandidate::getName).contains("拙政园");
    }

    @Test
    @DisplayName("TC-04 大模型给了结果但候选为空，同样要降级（空候选等于没答）")
    void emptyCandidatesTriggersFallback() {
        PoiClarifyService svc = new PoiClarifyService(poiSearch) {
            @Override
            ClarifyResponse callLlm(ClarifyRequest request, int round, int limit) {
                return null;
            }
        };
        ReflectionTestUtils.setField(svc, "apiKey", "test-key");
        given(poiSearch.searchCityDiverse(eq("成都"), anyInt()))
                .willReturn(List.of(poi("宽窄巷子", 30.66, 104.05)));
        given(poiSearch.searchByKeyword(anyString(), eq("成都"), anyInt()))
                .willReturn(List.of(poi("宽窄巷子", 30.66, 104.05)));

        ClarifyResponse res = svc.clarify(request("成都吃吃吃", "成都"));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getCandidates()).isNotEmpty();
    }

    // ------------------------------------------------------------------ 收敛

    @Test
    @DisplayName("TC-05 换一批：被排除的候选不会出现在结果里（LLM 与 POI 两路合并后仍要再筛）")
    void exclusionSurvivesMerge() {
        PoiClarifyService svc = new PoiClarifyService(poiSearch) {
            @Override
            ClarifyResponse callLlm(ClarifyRequest request, int round, int limit) {
                ClarifyResponse r = new ClarifyResponse();
                r.setCandidates(new ArrayList<>(List.of(
                        candidate("西湖"), candidate("灵隐寺"), candidate("宋城"))));
                r.setQuestions(new ArrayList<>());
                return r;
            }
        };
        ReflectionTestUtils.setField(svc, "apiKey", "test-key");
        given(poiSearch.searchCityDiverse(anyString(), anyInt())).willReturn(List.of());
        given(poiSearch.searchByKeyword(anyString(), anyString(), anyInt())).willReturn(List.of());

        ClarifyRequest req = request("杭州三日", "杭州");
        req.setExclude(List.of("西湖"));
        ClarifyResponse res = svc.clarify(req);

        assertThat(res.getCandidates()).extracting(ClarifyCandidate::getName)
                .doesNotContain("西湖")
                .contains("灵隐寺", "宋城");
    }

    @Test
    @DisplayName("TC-06 回显轮次，便于前端把结果与请求对上")
    void echoesRound() {
        PoiClarifyService svc = new PoiClarifyService(poiSearch) {
            @Override
            ClarifyResponse callLlm(ClarifyRequest request, int round, int limit) {
                return null;
            }
        };
        ReflectionTestUtils.setField(svc, "apiKey", "test-key");
        given(poiSearch.searchCityDiverse(eq("杭州"), anyInt()))
                .willReturn(List.of(poi("西湖", 30.24, 120.14)));
        given(poiSearch.searchByKeyword(anyString(), eq("杭州"), anyInt()))
                .willReturn(List.of(poi("西湖", 30.24, 120.14)));

        ClarifyRequest req = request("杭州", "杭州");
        req.setRound(3);

        assertThat(svc.clarify(req).getRound()).isEqualTo(3);
    }

    // ------------------------------------------------------------------ POI 回填

    @Test
    @DisplayName("TC-07 单条 POI 回填失败不得拖垮整批（其余照常带坐标）")
    void poiFailureIsIsolated() {
        PoiClarifyService svc = newService();
        List<ClarifyCandidate> list = new ArrayList<>(List.of(
                candidate("有坐标的"), candidate("查不到的"), candidate("也有坐标的")));
        given(poiSearch.searchByKeyword(eq("有坐标的"), anyString(), anyInt()))
                .willReturn(List.of(poi("有坐标的", 1.0, 2.0)));
        given(poiSearch.searchByKeyword(eq("也有坐标的"), anyString(), anyInt()))
                .willReturn(List.of(poi("也有坐标的", 3.0, 4.0)));
        given(poiSearch.searchByKeyword(eq("查不到的"), anyString(), anyInt()))
                .willThrow(new RuntimeException("高德超时"));

        svc.enrichWithPoi(list, "杭州");

        assertThat(list.get(0).isPoiMatched()).isTrue();
        assertThat(list.get(1).isPoiMatched()).isFalse();
        assertThat(list.get(2).isPoiMatched()).isTrue();
    }

    @Test
    @DisplayName("TC-08 无候选时 enrich 直接返回（不发起无谓的 POI 请求）")
    void enrichSkipsEmptyInput() {
        PoiClarifyService svc = newService();
        svc.enrichWithPoi(List.of(), "杭州");
        svc.enrichWithPoi(null, "杭州");
        org.mockito.Mockito.verifyNoInteractions(poiSearch);
    }

    // ------------------------------------------------------------------ 降级工具

    @Test
    @DisplayName("TC-09 POI 结果转候选：缺名字返回 null，正常项带坐标且来源标 fallback")
    void fromPoiConvertsOnlyNamed() {
        assertThat(PoiClarifyService.fromPoi(null)).isNull();
        assertThat(PoiClarifyService.fromPoi(Map.of("address", "某处"))).isNull();

        ClarifyCandidate c = PoiClarifyService.fromPoi(poi("西溪湿地", 30.26, 120.06));
        assertThat(c).isNotNull();
        assertThat(c.getName()).isEqualTo("西溪湿地");
        assertThat(c.getSource()).isEqualTo("fallback");
        assertThat(c.isPoiMatched()).isTrue();
        assertThat(c.getReason()).isNotBlank();
    }

    // ------------------------------------------------------------------ 城市识别兜底（v1.40.1）

    @Test
    @DisplayName("TC-10 没填城市框但描述里写了城市：LLM 不可用时，靠文本提取城市驱动高德 POI 出候选")
    void cityFromTextDrivesPoiFallback() {
        PoiClarifyService svc = newService();
        ReflectionTestUtils.setField(svc, "apiKey", ""); // LLM 不可用
        given(poiSearch.searchCityDiverse(eq("北京"), anyInt()))
                .willReturn(List.of(poi("故宫博物院", 39.91, 116.39), poi("颐和园", 39.99, 116.27)));
        given(poiSearch.searchByKeyword(anyString(), anyString(), anyInt())).willReturn(List.of());

        ClarifyResponse res = svc.clarify(request("我想去北京 想看历史文化", "")); // 城市框留空

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getCandidates()).extracting(ClarifyCandidate::getName).contains("故宫博物院");
        // 提取出的城市应回传给前端，便于后续规划/展示
        assertThat(res.getCity()).isEqualTo("北京");
    }

    @Test
    @DisplayName("TC-11 没填城市框且高德也不可用：从文本认出城市后用内置地标兜底出候选（离线也不消失）")
    void cityFromTextWithBuiltinFallback() {
        PoiClarifyService svc = newService();
        ReflectionTestUtils.setField(svc, "apiKey", ""); // LLM 不可用
        given(poiSearch.searchCityDiverse(anyString(), anyInt())).willReturn(List.of());
        given(poiSearch.searchByKeyword(anyString(), anyString(), anyInt())).willReturn(List.of());

        ClarifyResponse res = svc.clarify(request("我想去北京 想看历史文化", "")); // 城市框留空

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getCandidates()).isNotEmpty();
        assertThat(res.getCandidates()).extracting(ClarifyCandidate::getSource).contains("builtin");
        assertThat(res.getCity()).isEqualTo("北京");
        assertThat(res.isFallback()).isTrue();
    }

    @Test
    @DisplayName("TC-12 描述里压根没有城市且高德无果：诚实返回无候选，不再假装能澄清")
    void noCityAnywhereYieldsNoCandidates() {
        PoiClarifyService svc = newService();
        ReflectionTestUtils.setField(svc, "apiKey", "");
        given(poiSearch.searchCityDiverse(anyString(), anyInt())).willReturn(List.of());
        given(poiSearch.searchByKeyword(anyString(), anyString(), anyInt())).willReturn(List.of());

        ClarifyResponse res = svc.clarify(request("想去海边放空两天", ""));

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.getCandidates()).isNullOrEmpty();
    }

    // ------------------------------------------------------------------ 工具

    private static ClarifyRequest request(String rawInput, String city) {
        ClarifyRequest req = new ClarifyRequest();
        req.setRawInput(rawInput);
        req.setCity(city);
        req.setRound(1);
        req.setLimit(6);
        return req;
    }

    private static Map<String, Object> poi(String name, double lat, double lng) {
        return Map.of("name", name, "lat", lat, "lng", lng,
                "address", "某路某号", "rating", 4.4,
                "preferredDurationMin", 120, "type", "scenic");
    }

    private static ClarifyCandidate candidate(String name) {
        ClarifyCandidate c = new ClarifyCandidate();
        c.setName(name);
        c.setCategory("scenic");
        c.setReason("符合需求");
        c.setDurationMin(90);
        c.setSource("llm");
        return c;
    }
}
