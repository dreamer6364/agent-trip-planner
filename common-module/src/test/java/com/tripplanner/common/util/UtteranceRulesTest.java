package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 口语指代 / 省略判据的守卫（v1.45.0）。
 *
 * <p>这个类的失败方式特别阴：补错名字会直接删错景点，而且全程不报错。
 * 所以用例全部围绕"补出来的到底是不是用户最近说的那一个"，
 * 并刻意让「第一个活动」「最早提到的那个」「助手说的那个」都是错误答案 ——
 * 实现要是退化成偷懒写法（恒返回第一个活动名、或把助手的话也算进来）就会红。
 */
class UtteranceRulesTest {

    /** 刻意让 故宫 不是第一个活动：退化成"返回第一个"会拿错 */
    private static final List<Map<String, Object>> ACTS = List.of(
            Map.of("poi_name", "恭王府", "day", 1),
            Map.of("poi_name", "故宫", "day", 2),
            Map.of("poi_name", "颐和园", "day", 2));

    // ==================== 代词识别 ====================

    @Test
    @DisplayName("TC-01 指代词认得出，真名字不误判")
    void detectsPronoun() {
        assertThat(UtteranceRules.hasPronoun("把它删了")).isTrue();
        assertThat(UtteranceRules.hasPronoun("这个不要了")).isTrue();
        assertThat(UtteranceRules.hasPronoun("那个换成颐和园")).isTrue();
        assertThat(UtteranceRules.hasPronoun("去掉恭王府")).isFalse();
        assertThat(UtteranceRules.hasPronoun(null)).isFalse();
    }

    @Test
    @DisplayName("TC-02 剥代词：这个故宫 → 故宫，纯代词 → 空")
    void stripsPronoun() {
        assertThat(UtteranceRules.stripPronoun("这个故宫")).isEqualTo("故宫");
        assertThat(UtteranceRules.stripPronoun("那个颐和园")).isEqualTo("颐和园");
        assertThat(UtteranceRules.stripPronoun("故宫")).isEqualTo("故宫");
        // 「它」整体就是代词，剥完什么都不剩 —— 这才需要上下文
        assertThat(UtteranceRules.stripPronoun("它")).isEmpty();
        assertThat(UtteranceRules.stripPronoun(null)).isNull();
    }

    @Test
    @DisplayName("TC-03 needsContext：只有「没名字 / 只剩代词」才需要补")
    void decidesWhetherContextIsNeeded() {
        assertThat(UtteranceRules.needsContext(null)).isTrue();
        assertThat(UtteranceRules.needsContext("它")).isTrue();
        assertThat(UtteranceRules.needsContext("这个")).isTrue();
        assertThat(UtteranceRules.needsContext("故宫")).isFalse();
        assertThat(UtteranceRules.needsContext("这个故宫")).isFalse();
    }

    @Test
    @DisplayName("TC-04 复述句识别：再来一个 / 多一个")
    void detectsRepeat() {
        assertThat(UtteranceRules.isRepeatRequest("再来一个")).isTrue();
        assertThat(UtteranceRules.isRepeatRequest("多一个")).isTrue();
        assertThat(UtteranceRules.isRepeatRequest("来一个咖啡馆")).isTrue();
        assertThat(UtteranceRules.isRepeatRequest("加个咖啡馆")).isFalse();
    }

    // ==================== 最近提到过的名字 ====================

    @Test
    @DisplayName("TC-05 取用户最近点名的那个；助手话里的名字不算数")
    void picksLatestUserMentionedName() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "加个咖啡馆"),
                Map.of("role", "assistant", "content", "给你找了这几个地方"),
                Map.of("role", "user", "content", "故宫延长两小时"));

        // 助手那句在最末位且离现在最近，但里面没有行程名；
        // 倒数第二条才是用户点名的「故宫」。实现若把 assistant 也算进来就会取错。
        assertThat(UtteranceRules.lastMentionedName(history, ACTS)).isEqualTo("故宫");
    }

    @Test
    @DisplayName("TC-06 助手的话里同时出现新旧名字时，以用户的话为准")
    void ignoresAssistantWhenItMentionedAnotherName() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "把故宫换成颐和园"),
                Map.of("role", "assistant", "content", "已把恭王府加进第 1 天"));

        // 助手最后说的是「恭王府」——若把 assistant 也算进来就会补成恭王府，
        // 用户明明在说故宫/颐和园。「把故宫换成颐和园」里最后出现的是颐和园。
        assertThat(UtteranceRules.lastMentionedName(history, ACTS)).isEqualTo("颐和园");
    }

    @Test
    @DisplayName("TC-07 一句话里多个名字取最后出现的那个（最近的话题）")
    void picksLastOccurrenceInOneMessage() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "先去故宫，再去恭王府"));

        assertThat(UtteranceRules.lastMentionedName(history, ACTS)).isEqualTo("恭王府");
    }

    @Test
    @DisplayName("TC-08 点选候选时记的「选：XX」也要认（这是最新的事实）")
    void readsPickMessage() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "加个咖啡馆"),
                Map.of("role", "assistant", "content", "给你找了这几个地方，点一个就行"),
                Map.of("role", "user", "content", "选：颐和园"));

        assertThat(UtteranceRules.lastMentionedName(history, ACTS)).isEqualTo("颐和园");
    }

    @Test
    @DisplayName("TC-09 补不出来就返回 null —— 不猜、不退回第一个活动")
    void returnsNullWhenNothingMentioned() {
        List<Map<String, Object>> noName = List.of(
                Map.of("role", "user", "content", "你好"),
                Map.of("role", "assistant", "content", "你好，我能帮你改行程"));

        assertThat(UtteranceRules.lastMentionedName(noName, ACTS)).isNull();
        assertThat(UtteranceRules.lastMentionedName(List.of(), ACTS)).isNull();
        assertThat(UtteranceRules.lastMentionedName(null, ACTS)).isNull();
        assertThat(UtteranceRules.lastMentionedName(noName, List.of())).isNull();
    }

    // ==================== 上一轮说过的类别 ====================

    @Test
    @DisplayName("TC-10 「再来一个」要知道上一轮说的是哪一类")
    void recallsLastCategory() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "故宫太赶了"),
                Map.of("role", "user", "content", "加个咖啡馆"));

        assertThat(UtteranceRules.lastCategoryPhrase(history)).isEqualTo("咖啡馆");
    }

    @Test
    @DisplayName("TC-11 从没说过类别就返回 null（让上层出通用推荐或请用户说清楚）")
    void returnsNullWhenNoCategory() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "把故宫删了"));

        assertThat(UtteranceRules.lastCategoryPhrase(history)).isNull();
        assertThat(UtteranceRules.lastCategoryPhrase(null)).isNull();
    }
}
