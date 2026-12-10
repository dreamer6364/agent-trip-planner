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
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // ==================== v1.44.1：请求句式 + LLM 编地名 ====================

    @Test
    @DisplayName("TC-08 请求句 + LLM 擅自填了用户没说过的店名：拒绝 LLM 结果走兜底"
            + "（线上「推荐个老字号涮肉」被静默 add 成已有店名）")
    void requestSentence_withHallucinatedName_rejected() {
        EditIntent hallucinated = new EditIntent();
        hallucinated.setAction("add");
        hallucinated.setNewName("壹条龙涮肉(前门大街店)"); // 用户原话里根本没有这个店名
        hallucinated.setFallback(false);
        assertTrue(hallucinated.isComplete(), "前置条件：LLM 结果是完整的，必须靠本条守卫拦下");

        EditIntent intent = service.resolve(hallucinated, request("推荐个老字号涮肉"));

        assertFalse("add".equals(intent.getAction()) && !intent.isFallback(),
                "编出来的地名不能直接落地: " + intent);
        // 请求句应该交给对话/推荐链路（action 为空），而不是硬落地
        assertTrue(intent.isFallback(), "应走规则兜底并如实标记");
    }

    @Test
    @DisplayName("TC-09 请求句 + 新名字确实是用户写的词：保留意图，交给泛指出候选")
    void requestSentence_nameFromUser_kept() {
        EditIntent literal = new EditIntent();
        literal.setAction("add");
        literal.setNewName("老字号涮肉"); // 用户原话里就有这个词
        literal.setFallback(false);

        EditIntent intent = service.resolve(literal, request("推荐个老字号涮肉"));

        assertEquals("add", intent.getAction(), "用户自己写的词不能丢");
        assertTrue(intent.isNeedChoice(), "但「老字号涮肉」是需求不是店名，要出候选");
        assertEquals("推荐个老字号涮肉", intent.getPlaceQuery());
    }

    @Test
    @DisplayName("TC-10 不是请求句：LLM 结果照常采用（不能误伤正常改稿）")
    void nonRequest_llmResultKept() {
        EditIntent good = new EditIntent();
        good.setAction("add");
        good.setNewName("壹条龙涮肉(前门大街店)");
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("加个壹条龙涮肉(前门大街店)"));

        assertEquals("壹条龙涮肉(前门大街店)", intent.getNewName());
        assertFalse(intent.isFallback(), "正常改稿不该被请求句守卫误伤");
    }

    // ==================== v1.46.0：量词批指令 + LLM 猜目标 ====================

    @Test
    @DisplayName("TC-11 「把所有的都删了」+ LLM 猜了个真活动：拒绝猜的，退回规则兜底")
    void quantifierBatch_llmGuessRejected() {
        // E2E 真出过：LLM 把第一天的午餐填进 targetName，一条真活动被静默删掉
        EditIntent guessed = new EditIntent();
        guessed.setAction("remove");
        guessed.setTargetName("午餐·楼外楼"); // 原话里根本没有这个词
        guessed.setFallback(false);
        assertTrue(guessed.isComplete(), "前置条件：LLM 结果本身是完整的");

        EditIntent intent = service.resolve(guessed, request("把所有的都删了"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("remove", intent.getAction(), "规则仍认出删除意图");
        assertTrue(intent.getTargetName() == null || intent.getTargetName().isBlank(),
                "量词剥空后不能留下猜的名字: " + intent.getTargetName());
        assertFalse(intent.isComplete(), "剥空后不完整 → 请用户说清楚");
    }

    @Test
    @DisplayName("TC-12 量词句但目标确实是原话里的词：不误伤（「把所有的行程里故宫都删了」）")
    void quantifierBatch_namedInRaw_kept() {
        EditIntent good = new EditIntent();
        good.setAction("remove");
        good.setTargetName("故宫"); // 用户原话里写了故宫
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("把所有的行程里故宫都删了"));

        assertFalse(intent.isFallback(), "目标在原话里就不能拦: " + intent);
        assertEquals("故宫", intent.getTargetName());
    }

    @Test
    @DisplayName("TC-13 裸「都」不触发量词守卫：「成都不要了」不能被误拦")
    void bareDuNotQuantifier() {
        EditIntent good = new EditIntent();
        good.setAction("remove");
        good.setTargetName("宽窄巷子");
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("成都不要了，宽窄巷子也删了吧"));

        assertFalse(intent.isFallback(), "裸「都」不是强量词: " + intent);
    }

    // ==================== v1.50.0：交换被 LLM 误判成替换 ====================

    @Test
    @DisplayName("TC-14 「交换 A 和 B 的位置」+ LLM 判成 replace：拒绝它，走规则得到 swap"
            + "（线上原句：replace 把颐和园换成了第二个国家博物馆）")
    void swapMisreadAsReplace_rejected() {
        EditIntent misread = new EditIntent();
        misread.setAction("replace");
        misread.setTargetName("颐和园");
        misread.setNewName("国家博物馆");
        misread.setFallback(false);
        assertTrue(misread.isComplete(), "前置条件：LLM 结果本身是完整的，必须靠守卫拦下");

        EditIntent intent = service.resolve(misread, request("请你帮我交换颐和园和国家博物馆的位置"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("swap", intent.getAction(),
                "规则要识别成交换而不是替换：替换会把颐和园换成第二个国家博物馆");
        assertEquals("颐和园", intent.getTargetName());
        assertEquals("国家博物馆", intent.getNewName());
    }

    @Test
    @DisplayName("TC-15 没有交换动词时 LLM 的 replace 照常采用（守卫不能误伤普通替换）")
    void replaceWithoutSwapWords_kept() {
        EditIntent good = new EditIntent();
        good.setAction("replace");
        good.setTargetName("故宫");
        good.setNewName("颐和园");
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("把故宫换成颐和园"));

        assertFalse(intent.isFallback(), "普通替换不能被交换守卫误伤: " + intent);
        assertEquals("replace", intent.getAction());
        assertEquals("颐和园", intent.getNewName());
    }

    // ==================== v1.51.0：撤销/移动/平移被 LLM 误判 ====================

    @Test
    @DisplayName("TC-16 「恢复到 v3」+ LLM 判成 remove：拒绝它，走规则得到 undo")
    void undoMisreadAsEdit_rejected() {
        EditIntent misread = new EditIntent();
        misread.setAction("remove");
        misread.setTargetName("v3");
        misread.setFallback(false);
        assertTrue(misread.isComplete(), "前置条件：LLM 结果本身是完整的");

        EditIntent intent = service.resolve(misread, request("恢复到 v3"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("undo", intent.getAction());
        assertEquals(3, intent.getVersionNum());
    }

    @Test
    @DisplayName("TC-17 「把故宫改到第三天」+ LLM 判成 replace：拒绝它，走规则得到 move")
    void moveMisreadAsEdit_rejected() {
        EditIntent misread = new EditIntent();
        misread.setAction("replace");
        misread.setTargetName("故宫");
        misread.setNewName("第三天");
        misread.setFallback(false);
        assertTrue(misread.isComplete(), "前置条件：LLM 结果本身是完整的");

        EditIntent intent = service.resolve(misread, request("把故宫改到第三天"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("move", intent.getAction());
        assertEquals("故宫", intent.getTargetName());
        assertEquals(3, intent.getDay());
    }

    @Test
    @DisplayName("TC-18 「故宫提前半小时」+ LLM 判成 retime：拒绝它，走规则得到 shift(-30)")
    void shiftMisreadAsRetime_rejected() {
        EditIntent misread = new EditIntent();
        misread.setAction("retime");
        misread.setTargetName("故宫");
        misread.setDurationMin(30);
        misread.setFallback(false);
        assertTrue(misread.isComplete(), "前置条件：LLM 结果本身是完整的");

        EditIntent intent = service.resolve(misread, request("故宫提前半小时"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("shift", intent.getAction());
        assertEquals(-30, intent.getShiftMin());
        assertTrue(intent.getDurationMin() == null,
                "提前的 30 分钟不能被当成游览时长: " + intent.getDurationMin());
    }

    @Test
    @DisplayName("TC-19 普通时长改稿不触发 shift 守卫（「故宫只留1小时」仍是 retime）")
    void retimeWithoutShiftWords_kept() {
        EditIntent good = new EditIntent();
        good.setAction("retime");
        good.setTargetName("故宫");
        good.setDurationMin(60);
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("故宫只留1小时"));

        assertFalse(intent.isFallback(), "普通调时长不能被 shift 守卫误伤: " + intent);
        assertEquals("retime", intent.getAction());
        assertEquals(60, intent.getDurationMin());
    }

    @Test
    @DisplayName("TC-20 「把第二天整体推迟半小时」+ LLM 填了没点名的景点：拒绝它，走规则得到整天 shift")
    void shiftTargetNotInRaw_rejected() {
        EditIntent misread = new EditIntent();
        misread.setAction("shift");
        misread.setShiftMin(30);
        misread.setTargetName("恭王府");
        misread.setDay(2);
        misread.setFallback(false);
        assertTrue(misread.isComplete(), "前置条件：LLM 结果本身是完整的");

        EditIntent intent = service.resolve(misread, request("把第二天整体推迟半小时"));

        assertTrue(intent.isFallback(), "必须退回规则兜底: " + intent);
        assertEquals("shift", intent.getAction());
        assertEquals(30, intent.getShiftMin());
        assertEquals(2, intent.getDay());
        assertNull(intent.getTargetName(), "整体平移不能被塞成单个景点");
    }

    @Test
    @DisplayName("TC-21 「故宫提前半小时」+ LLM 给的是原话里的名字：保留 LLM 结果")
    void shiftTargetInRaw_kept() {
        EditIntent good = new EditIntent();
        good.setAction("shift");
        good.setShiftMin(-30);
        good.setTargetName("故宫");
        good.setFallback(false);

        EditIntent intent = service.resolve(good, request("故宫提前半小时"));

        assertFalse(intent.isFallback(), "原话点名的 shift 不能被守卫误伤: " + intent);
        assertEquals("shift", intent.getAction());
        assertEquals("故宫", intent.getTargetName());
        assertEquals(-30, intent.getShiftMin());
    }

    @Test
    @DisplayName("TC-23 口语简称：把「博物馆」补全成行程里唯一的「警察局博物馆」")
    void shortNameResolvedToRealActivity() {
        EditIntentRequest req = request("把博物馆换成星巴克");
        req.setActivities(List.of(
                Map.of("poi_name", "警察局博物馆", "day", 1),
                Map.of("poi_name", "故宫", "day", 2)));

        EditIntent intent = service.parse(req);

        assertEquals("replace", intent.getAction());
        assertEquals("警察局博物馆", intent.getTargetName(),
                "用户说简称，解析要对照行程补全成真实全名，否则落地侧永远找不到");
        assertEquals("星巴克", intent.getNewName(), "新名字是用户自己写的，不能被补全逻辑改写");
    }

    @Test
    @DisplayName("TC-24 多个候选含同一简称时不猜，保留原话交回用户说清楚")
    void shortNameAmbiguous_keepsOriginal() {
        EditIntentRequest req = request("把博物馆删了");
        req.setActivities(List.of(
                Map.of("poi_name", "警察局博物馆", "day", 1),
                Map.of("poi_name", "中国丝绸博物馆", "day", 2)));

        EditIntent intent = service.parse(req);

        assertEquals("remove", intent.getAction());
        assertEquals("博物馆", intent.getTargetName(),
                "两个候选都含「博物馆」时替用户挑一个，可能删错景点");
    }

    @Test
    @DisplayName("TC-25 原话没写的目标名不许补全（LLM 幻觉目标不能借补全坐实成真景点）")
    void shortNameNotInRaw_noResolve() {
        EditIntentRequest req = request("把它删了");
        req.setActivities(List.of(Map.of("poi_name", "警察局博物馆", "day", 1)));
        EditIntent hallucinated = new EditIntent();
        hallucinated.setAction("remove");
        hallucinated.setTargetName("博物馆"); // 原话里没有「博物馆」这个词

        EditIntent out = IntentParserService.resolveShortName(hallucinated, req);

        assertEquals("博物馆", out.getTargetName(), "原话没写的词不许补全，否则会删错景点");
    }

    @Test
    @DisplayName("TC-26 replace 的 newName 不被补全（那是用户要写入的新地点）")
    void shortName_replaceNewNameNotTouched() {
        EditIntentRequest req = request("把博物馆换成故宫");
        req.setActivities(List.of(
                Map.of("poi_name", "警察局博物馆", "day", 1),
                Map.of("poi_name", "故宫博物院", "day", 2)));
        EditIntent intent = new EditIntent();
        intent.setAction("replace");
        intent.setTargetName("博物馆");
        intent.setNewName("故宫");

        EditIntent out = IntentParserService.resolveShortName(intent, req);

        assertEquals("警察局博物馆", out.getTargetName(), "targetName 仍要补全");
        assertEquals("故宫", out.getNewName(), "newName 是用户要写入的，不能被改写");
    }

    @Test
    @DisplayName("TC-27 swap 的两个名字都补全（都是要定位的行程活动）")
    void shortName_swapBothResolved() {
        EditIntentRequest req = request("交换博物馆和美术馆的位置");
        req.setActivities(List.of(
                Map.of("poi_name", "警察局博物馆", "day", 1),
                Map.of("poi_name", "城市美术馆", "day", 2)));
        EditIntent intent = new EditIntent();
        intent.setAction("swap");
        intent.setTargetName("博物馆");
        intent.setNewName("美术馆");

        EditIntent out = IntentParserService.resolveShortName(intent, req);

        assertEquals("警察局博物馆", out.getTargetName());
        assertEquals("城市美术馆", out.getNewName());
    }

    @Test
    @DisplayName("TC-28 补全后同步 summary，给用户的解释与真正改的对象一致")
    void shortName_summarySynchronized() {
        EditIntentRequest req = request("把博物馆换成星巴克");
        req.setActivities(List.of(Map.of("poi_name", "警察局博物馆", "day", 1)));
        EditIntent intent = new EditIntent();
        intent.setAction("replace");
        intent.setTargetName("博物馆");
        intent.setNewName("星巴克");
        intent.setSummary("理解为：把博物馆替换为星巴克");

        EditIntent out = IntentParserService.resolveShortName(intent, req);

        assertEquals("警察局博物馆", out.getTargetName());
        assertTrue(out.getSummary() != null && out.getSummary().contains("警察局博物馆"),
                "summary 不同步，用户会以为系统改错了对象");
    }

    @Test
    @DisplayName("TC-29 句首礼貌前缀不能被吞进 targetName（请你把博物馆…）")
    void politePrefixDoesNotBecomeTargetName() {
        EditIntentRequest req = request("请你把博物馆换成星巴克");
        req.setActivities(List.of(Map.of("poi_name", "警察局博物馆", "day", 1)));

        EditIntent intent = service.parse(req);

        assertEquals("replace", intent.getAction());
        assertEquals("警察局博物馆", intent.getTargetName(),
                "「请你」要从名字里剥掉，否则简称补全和落地查找都对不上");
        assertEquals("星巴克", intent.getNewName());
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
