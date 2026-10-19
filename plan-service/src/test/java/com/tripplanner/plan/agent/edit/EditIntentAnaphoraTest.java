package com.tripplanner.plan.agent.edit;

import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「指代 / 省略」解析守卫（v1.45.0）。
 *
 * <p>改的是用户最常遇到的一种挫败：第一轮说「故宫太赶了」，第二轮说「把它删了」，
 * 助手回一句"没能理解这句改稿指令"。人对话里第二轮省略主语是常态，
 * 补不上这一课，助手就永远是"每句话都得重新说全"的机器人。
 *
 * <h3>断言取向</h3>
 * 补全<b>成功</b>的用例必须同时配一条<b>没上下文就该失败</b>的用例 ——
 * 只测"能补上"的话，把实现退化成"恒返回行程里第一个景点"照样全绿，
 * 而那个退化在线上就是"用户说删它，系统删了别的地方"。
 */
class EditIntentAnaphoraTest {

    /** 故宫刻意不排在第一位：退化成"返回第一个活动"会拿错 */
    private static final List<Map<String, Object>> ACTS = List.of(
            Map.of("poi_name", "恭王府", "day", 1),
            Map.of("poi_name", "故宫", "day", 2),
            Map.of("poi_name", "颐和园", "day", 2));

    /** 最近一次被用户点名的是「故宫延长两小时」里的故宫 */
    private static final List<Map<String, Object>> HISTORY = List.of(
            Map.of("role", "user", "content", "加个咖啡馆"),
            Map.of("role", "assistant", "content", "给你找了这几个地方，点一个就行"),
            Map.of("role", "user", "content", "故宫延长两小时"));

    // ==================== 代词 ====================

    @Test
    @DisplayName("TC-01 「把它删了」：从上一轮补出故宫")
    void resolvesPronounTarget() {
        EditIntent it = parse("把它删了", true);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-02 没有上下文时绝不硬猜：目标留空、意图不完整")
    void doesNotGuessWithoutContext() {
        EditIntent it = parse("把它删了", false);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isNull();
        assertThat(it.isComplete()).isFalse();
    }

    @Test
    @DisplayName("TC-03 「这个不要了」：只剩代词也要能补")
    void resolvesDemonstrative() {
        EditIntent it = parse("这个不要了", true);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isEqualTo("故宫");
    }

    @Test
    @DisplayName("TC-04 「这个故宫太赶了」：代词 + 真名，剥掉代词就是真名")
    void stripsPronounButKeepsName() {
        EditIntent it = parse("这个故宫太赶了", true);

        assertThat(it.getAction()).isEqualTo("diagnose");
        assertThat(it.getTargetName()).isEqualTo("故宫");
    }

    // ==================== 口语动词：名字在动词前 / 把字句 ====================

    @Test
    @DisplayName("TC-05 「故宫不要了」：倒装句直接抽名字，不靠上下文")
    void parsesInvertedRemove() {
        // 故意不给历史：这句本来就写全了名字，靠上下文补出来的同名结果是蒙的
        EditIntent it = parse("故宫不要了", false);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-06 倒装句前面的「第二天下午的」不能并进名字里")
    void stripsSceneBeforeInvertedRemove() {
        EditIntent it = parse("第二天下午的故宫不要了", false);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getDay()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-07 把字句：「把故宫删了」（动词在名字后面）")
    void parsesBaSentence() {
        EditIntent it = parse("把故宫删了", false);

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).isEqualTo("故宫");
    }

    @Test
    @DisplayName("TC-08 「删了」这个最口语的说法要认（原表只有「删掉」）")
    void recognizesColloquialVerb() {
        assertThat(parse("恭王府删了", false).getTargetName()).isEqualTo("恭王府");
        assertThat(parse("把颐和园撤掉", false).getTargetName()).isEqualTo("颐和园");
    }

    // ==================== 复述句 ====================

    @Test
    @DisplayName("TC-09 「再来一个」：用上一轮说过的类别补，并转为候选")
    void resolvesRepeatAdd() {
        EditIntentRequest req = request("再来一个", true);
        EditIntent it = new IntentParserService().resolve(null, req);

        assertThat(it.getAction()).isEqualTo("add");
        assertThat(it.getNewName()).isEqualTo("咖啡馆");
        // 泛指词不能直接落库 —— 必须出候选让用户挑
        assertThat(it.isNeedChoice()).isTrue();
    }

    @Test
    @DisplayName("TC-10 「来一个咖啡馆」：后面跟着真名字，不用靠上下文")
    void parsesRepeatAddWithName() {
        EditIntent it = parse("来一个咖啡馆", false);

        assertThat(it.getAction()).isEqualTo("add");
        assertThat(it.getNewName()).isEqualTo("咖啡馆");
    }

    @Test
    @DisplayName("TC-11 「再来一个」但没说过任何类别 → 不完整，不硬塞")
    void repeatAddWithoutCategoryStaysIncomplete() {
        EditIntent it = parse("再来一个", false);

        assertThat(it.getAction()).isEqualTo("add");
        assertThat(it.isComplete()).isFalse();
    }

    @Test
    @DisplayName("TC-11b 补不出来时摘要里不能出现 null（用户会看到「新增 null」）")
    void summaryNeverPrintsNull() {
        assertThat(parse("再来一个", false).getSummary()).doesNotContain("null");
        assertThat(parse("把它删了", false).getSummary()).doesNotContain("null");
        assertThat(parse("把故宫换成别的", false).getSummary()).doesNotContain("null");
    }

    // ==================== 时间与搬动 ====================

    @Test
    @DisplayName("TC-12 「故宫待 2 小时」：名字在时长前面也要捞得出来")
    void extractsNameBeforeDuration() {
        EditIntent it = parse("故宫待 2 小时", false);

        assertThat(it.getAction()).isEqualTo("retime");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getDurationMin()).isEqualTo(120);
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-13 「故宫提前一小时」是 shift（开始时刻 -60），不是 retime 缩短时长")
    void moveWordIsShiftNotDiagnose() {
        EditIntent it = parse("故宫提前一小时", false);

        assertThat(it.getAction()).isEqualTo("shift");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getShiftMin()).isEqualTo(-60);
        assertThat(it.getDurationMin()).isNull();
    }

    @Test
    @DisplayName("TC-14 「挪到下午」是改时段的 move，不能被当成一句抱怨")
    void moveToTimeOfDayIsMove() {
        EditIntent it = parse("挪到下午", false);

        assertThat(it.getAction()).isEqualTo("move");
        assertThat(it.getTimeOfDay()).isEqualTo("afternoon");
        // 没点名景点、也没说第几天 → 不完整，交给落地侧去问，不许自己编一个
        assertThat(it.isComplete()).isFalse();
    }

    // ==================== 整天平移不补景点名 ====================

    @Test
    @DisplayName("TC-18 「把第二天整体推迟半小时」是整天平移，不许从历史里补一个景点名")
    void wholeDayShiftKeepsNullTarget() {
        // 历史里最近点过名的是故宫（见 HISTORY）——补全逻辑若把它塞进来，
        // 整天平移就退化成"只挪故宫半小时"，用户看到的又是"改错了地方"
        EditIntent it = parse("把第二天整体推迟半小时", true);

        assertThat(it.getAction()).isEqualTo("shift");
        assertThat(it.getDay()).isEqualTo(2);
        assertThat(it.getShiftMin()).isEqualTo(30);
        assertThat(it.isComplete()).isTrue();
        assertThat(it.getTargetName()).isNull();
    }

    // ==================== LLM 路径也要补（唯一出口） ====================

    @Test
    @DisplayName("TC-15 LLM 给的 targetName 就是个「它」时，出口要补成真名")
    void llmPathAlsoResolvesAnaphora() {
        EditIntent llm = new EditIntent();
        llm.setAction("remove");
        llm.setTargetName("它");
        llm.setSummary("用户想删掉它");
        llm.setConfidence(0.9);

        EditIntent out = new IntentParserService().resolve(llm, request("把它删了", true));

        assertThat(out.getTargetName()).isEqualTo("故宫");
        // 摘要里还写着「它」就成了病句，必须重写
        assertThat(out.getSummary()).doesNotContain("它");
        assertThat(out.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-16 提示词要带上最近对话，并写清指代怎么补")
    void promptCarriesHistory() {
        String prompt = EditIntentRules.buildPrompt(request("把它删了", true));

        assertThat(prompt).contains("最近对话");
        assertThat(prompt).contains("故宫延长两小时");
        assertThat(prompt).contains("补不出来");
    }

    // ==================== 回归：老说法不能因为改动词表而坏掉 ====================

    @Test
    @DisplayName("TC-17 老说法照常解析（去掉 / 换成 / 太赶 → diagnose）")
    void keepsExistingBehaviour() {
        assertThat(parse("去掉恭王府", false).getTargetName()).isEqualTo("恭王府");
        EditIntent rep = parse("把故宫换成颐和园", false);
        assertThat(rep.getAction()).isEqualTo("replace");
        assertThat(rep.getNewName()).isEqualTo("颐和园");
        // 只抱怨赶/满仍然走诊断，不能被新增的「挪/提前」抢走
        assertThat(parse("第二天下午太赶了", false).getAction()).isEqualTo("diagnose");
        assertThat(parse("太满了", false).getAction()).isEqualTo("diagnose");
    }

    // ==================== 工具 ====================

    private static EditIntent parse(String text, boolean withHistory) {
        return EditIntentRules.parse(request(text, withHistory));
    }

    private static EditIntentRequest request(String text, boolean withHistory) {
        EditIntentRequest req = new EditIntentRequest();
        req.setRawInput(text);
        req.setCity("北京");
        req.setActivities(ACTS);
        req.setHistory(withHistory ? HISTORY : List.of());
        return req;
    }
}
