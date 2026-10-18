package com.tripplanner.plan.agent.edit;

import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交通方式改稿解析守卫（v1.46.0 ISSUE-061）。
 *
 * <h3>守的是什么</h3>
 * 截图事故：用户说「请你帮我把所有的行程的工具 都换成地铁」，REPLACE 的懒惰匹配
 * 把「都」抽成了目标景点，回复变成「没找到要替换的景点「都」」。这条链路断在
 * <b>三</b>个地方，每处都必须有独立守卫：
 * <ol>
 *   <li>transport 分支没抢在 REPLACE 之前 → 句子被当替换；</li>
 *   <li>量词没剥 → 「都」「所有的」被当地名；</li>
 *   <li>isComplete 不认 transport → 走对话兜底回「没能理解」。</li>
 * </ol>
 */
class EditIntentTransportTest {

    private static final List<Map<String, Object>> ACTS = List.of(
            Map.of("poi_name", "恭王府", "day", 1),
            Map.of("poi_name", "故宫", "day", 2));

    // ==================== 截图原句 ====================

    @Test
    @DisplayName("TC-01 截图原句：识别为 transport 而不是「把「都」换成地铁」")
    void screenshotSentence() {
        EditIntent it = parse("请你帮我把所有的行程的工具 都换成地铁");

        assertThat(it.getAction()).as("不能是 replace，否则又把「都」当景点").isEqualTo("transport");
        assertThat(it.getNewName()).isEqualTo("地铁");
        assertThat(it.getTargetName()).as("transport 的目标就是交通段，不该有 targetName").isNull();
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-02 常规说法：把所有的交通都换成地铁")
    void classicSentence() {
        EditIntent it = parse("把所有的交通都换成地铁");

        assertThat(it.getAction()).isEqualTo("transport");
        assertThat(it.getNewName()).isEqualTo("地铁");
        assertThat(it.getSummary()).contains("地铁/公交").doesNotContain("null");
    }

    @Test
    @DisplayName("TC-03 说了第几天就带上 day：第二天交通改成打车")
    void honorsDay() {
        EditIntent it = parse("把第二天的交通改成打车");

        assertThat(it.getAction()).isEqualTo("transport");
        assertThat(it.getNewName()).isEqualTo("打车");
        assertThat(it.getDay()).isEqualTo(2);
    }

    // ==================== 不能误判 ====================

    @Test
    @DisplayName("TC-04 「地铁站附近加个咖啡馆」是 add，不是 transport")
    void metroStationIsAdd() {
        EditIntent it = parse("在地铁站附近加个咖啡馆");

        assertThat(it.getAction()).isEqualTo("add");
    }

    @Test
    @DisplayName("TC-05 普通替换不受影响：把故宫换成颐和园")
    void replaceRegression() {
        EditIntent it = parse("把故宫换成颐和园");

        assertThat(it.getAction()).isEqualTo("replace");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getNewName()).isEqualTo("颐和园");
    }

    @Test
    @DisplayName("TC-06 量词防御：「把所有的都删了」剥掉量词后剩不下名字 → 不完整，绝不拿「都」当景点")
    void quantifierOnlyTargetStaysIncomplete() {
        EditIntent it = parse("把所有的都删了");

        assertThat(it.getAction()).isEqualTo("remove");
        assertThat(it.getTargetName()).as("「都」不是地名，必须置空").isNull();
        assertThat(it.isComplete()).isFalse();
    }

    @Test
    @DisplayName("TC-07 闲聊不算改稿：地铁方便吗 → 无动作")
    void chatIsNotTransport() {
        EditIntent it = parse("地铁方便吗");

        assertThat(it.getAction()).isNull();
    }

    // ==================== 工具 ====================

    private static EditIntent parse(String text) {
        EditIntentRequest req = new EditIntentRequest();
        req.setRawInput(text);
        req.setCity("北京");
        req.setActivities(ACTS);
        req.setHistory(List.of());
        return EditIntentRules.parse(req);
    }
}
