package com.tripplanner.plan.agent.edit;

import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 改稿意图解析守卫（v1.42.0 功能 2A）。
 *
 * <h3>这里守什么</h3>
 * 本机 LLM 不稳定（频繁 429）是已知事实，所以「LLM 不可用 / LLM 给了半成品」时
 * 规则兜底必须接得住。特别是<b>半成品</b>：LLM 返回「有 action 但缺 newName」时，
 * 早期实现直接用它，整轮改稿就失败了 —— 而规则本来能解析出来。
 */
class IntentParserServiceTest {

    private IntentParserService service;

    @BeforeEach
    void setUp() {
        service = new IntentParserService();
        // apiKey 置空 → callLlm 直接返回 null，走规则兜底
        ReflectionTestUtils.setField(service, "apiKey", "");
        ReflectionTestUtils.setField(service, "model", "glm-4.5-flash");
        ReflectionTestUtils.setField(service, "baseUrl", "https://open.bigmodel.cn/api/paas/v4");
        ReflectionTestUtils.setField(service, "timeoutSeconds", 30);
        ReflectionTestUtils.setField(service, "temperature", 0.1);
        ReflectionTestUtils.setField(service, "maxTokens", 1024);
    }

    @Test
    @DisplayName("TC-01 LLM 不可用：规则兜底能解析「加个咖啡馆」并标记 needChoice")
    void llmUnavailable_rulesFallbackWorks() {
        EditIntent intent = service.parse(request("加个咖啡馆"));

        assertEquals("add", intent.getAction(), "LLM 不可用时规则要接得住: " + intent);
        assertEquals("咖啡馆", intent.getNewName());
        assertTrue(intent.isFallback(), "兜底结果要如实标记");
        assertTrue(intent.isNeedChoice(), "泛指词必须标记 needChoice，否则会被当地名落库");
        assertEquals("加个咖啡馆", intent.getPlaceQuery(), "推荐查询要带原话");
    }

    @Test
    @DisplayName("TC-02 规则兜底对真地名不标记 needChoice（不能误伤）")
    void rulesFallback_realNameNoNeedChoice() {
        EditIntent intent = service.parse(request("加个天坛"));

        assertEquals("add", intent.getAction());
        assertEquals("天坛", intent.getNewName());
        assertFalse(intent.isNeedChoice(), "真地名不该弹候选，那是纯粹的打扰");
    }

    @Test
    @DisplayName("TC-03 规则也认不出：返回空意图 + 可操作提示，不返回 null")
    void nothingMatches_returnsEmptyIntentWithNotice() {
        EditIntent intent = service.parse(request("随便来点什么吧"));

        assertNotNull(intent, "不能返回 null，否则调用方各自判空迟早漏一处");
        assertFalse(intent.isComplete(), "认不出时不该装作完整");
        assertEquals("没能理解这句改稿指令", intent.getNotice());
    }

    @Test
    @DisplayName("TC-04 replace 的泛指新名也标记 needChoice（把故宫换成别的博物馆）")
    void replaceWithVagueName_marked() {
        EditIntent intent = service.parse(request("把故宫换成别的博物馆"));

        assertEquals("replace", intent.getAction());
        assertEquals("故宫", intent.getTargetName());
        assertEquals("别的博物馆", intent.getNewName());
        assertTrue(intent.isNeedChoice(), "换成泛指词同样要先给候选");
    }

    @Test
    @DisplayName("TC-05 remove / retime 不标记 needChoice（不写新地名就没有假地点问题）")
    void removeAndRetime_notMarked() {
        EditIntent removed = service.parse(request("删掉第三天的恭王府"));
        assertEquals("remove", removed.getAction());
        assertFalse(removed.isNeedChoice(), "删除不该弹候选");

        EditIntent retimed = service.parse(request("故宫只留1小时"));
        assertEquals("retime", retimed.getAction());
        assertFalse(retimed.isNeedChoice(), "调时长不该弹候选");
    }

    @Test
    @DisplayName("TC-06 LLM 给了半成品：丢弃它走规则兜底，不能整轮失败")
    void incompleteLlmResult_fallsBackToRules() {
        // 本机 LLM 抖动时的真实形态：有 action 但缺 newName
        EditIntent halfBaked = new EditIntent();
        halfBaked.setAction("add");
        halfBaked.setNewName(null);
        halfBaked.setFallback(false);
        assertFalse(halfBaked.isComplete(), "前置条件：这个 LLM 结果确实不完整");

        EditIntent intent = service.resolve(halfBaked, request("加个咖啡馆"));

        assertEquals("add", intent.getAction(), "半成品要被规则结果取代");
        assertEquals("咖啡馆", intent.getNewName(), "规则应解析出具体名字");
        assertTrue(intent.isFallback(), "走了兜底要如实标记");
        assertTrue(intent.isNeedChoice(), "泛指词仍要标记 needChoice");
    }

    @Test
    @DisplayName("TC-07 LLM 给了完整结果：采用它，不盖成 fallback")
    void completeLlmResult_isUsed() {
        EditIntent good = new EditIntent();
        good.setAction("add");
        good.setNewName("天坛");
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("加个天坛"));

        assertEquals("天坛", intent.getNewName());
        assertFalse(intent.isFallback(), "走了 LLM 就不该标 fallback");
        assertFalse(intent.isNeedChoice(), "真地名不弹候选");
    }

    private static EditIntentRequest request(String rawInput) {
        EditIntentRequest r = new EditIntentRequest();
        r.setRawInput(rawInput);
        r.setCity("北京");
        r.setActivities(List.of(
                Map.of("name", "故宫", "day", 2),
                Map.of("name", "恭王府", "day", 3)));
        r.setRound(1);
        return r;
    }
}
