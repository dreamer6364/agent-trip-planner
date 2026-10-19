package com.tripplanner.plan.agent.edit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交换景点位置的解析守卫（v1.50.0）。
 *
 * <h3>守的是什么</h3>
 * 用户实测：「请你帮我交换颐和园和国家博物馆的位置」链路里没有 swap 动作，
 * LLM 把它判成 replace(颐和园 → 国家博物馆)，一条真活动被静默换成另一条的
 * 重复副本 —— 数据破坏后用户才发现系统"听不懂"。
 *
 * <p>这里守三层：① 口语各种说法的规则识别；② 交换句绝不落进 REPLACE；
 * ③ LLM 白名单与提示词都认 swap。
 */
class EditIntentSwapTest {

    @Test
    @DisplayName("TC-01 用户原句：请你帮我交换颐和园和国家博物馆的位置 → swap 两个名字都齐")
    void userSentence() {
        EditIntent it = parse("请你帮我交换颐和园和国家博物馆的位置");

        assertThat(it.getAction()).as("不能是 replace —— 那是把颐和园换成国博的重复副本")
                .isEqualTo("swap");
        assertThat(it.getTargetName()).isEqualTo("颐和园");
        assertThat(it.getNewName()).isEqualTo("国家博物馆");
        assertThat(it.isComplete()).isTrue();
        assertThat(it.getSummary()).contains("颐和园").contains("国家博物馆");
    }

    @Test
    @DisplayName("TC-02 把字句：把颐和园和国家博物馆的位置交换一下 → swap")
    void baSentence() {
        EditIntent it = parse("把颐和园和国家博物馆的位置交换一下");

        assertThat(it.getAction()).isEqualTo("swap");
        assertThat(it.getTargetName()).isEqualTo("颐和园");
        assertThat(it.getNewName()).isEqualTo("国家博物馆");
    }

    @Test
    @DisplayName("TC-03 倒装句：颐和园和国家博物馆换个位置 → swap")
    void postVerbSentence() {
        EditIntent it = parse("颐和园和国家博物馆换个位置");

        assertThat(it.getAction()).isEqualTo("swap");
        assertThat(it.getTargetName()).isEqualTo("颐和园");
        assertThat(it.getNewName()).isEqualTo("国家博物馆");
    }

    @Test
    @DisplayName("TC-04 普通替换不误伤：把故宫换成颐和园 → 仍是 replace")
    void replaceRegression() {
        EditIntent it = parse("把故宫换成颐和园");

        assertThat(it.getAction()).isEqualTo("replace");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getNewName()).isEqualTo("颐和园");
    }

    @Test
    @DisplayName("TC-05 只说「交换一下」没给名字：不臆造 swap，请用户说清楚")
    void missingNamesStaysIncomplete() {
        EditIntent it = parse("帮我交换一下位置");

        assertThat(it.getAction()).isNotEqualTo("swap");
        assertThat(it.isComplete()).isFalse();
    }

    @Test
    @DisplayName("TC-06 换自己：交换颐和园和颐和园不成立（换 = 没换），有活动清单也不误切")
    void sameNameRejected() {
        List<Map<String, Object>> acts = List.of(Map.of("poi_name", "颐和园", "day", 1));

        assertThat(EditIntentRules.swapNames("交换颐和园和颐和园的位置", acts)).isNull();
        assertThat(EditIntentRules.swapNames("交换颐和园和颐和园的位置", List.of())).isNull();
    }

    @Test
    @DisplayName("TC-07 LLM 白名单接受 swap（prompt 里写了就绝不能又被丢弃）")
    void llmJsonAcceptsSwap() throws Exception {
        String json = "{\"action\":\"swap\",\"targetName\":\"颐和园\","
                + "\"newName\":\"国家博物馆\",\"confidence\":0.9,\"summary\":\"换个顺序\"}";
        EditIntent it = EditIntentRules.fromJson(new ObjectMapper().readTree(json), "交换一下");

        assertThat(it).isNotNull();
        assertThat(it.getAction()).isEqualTo("swap");
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-08 提示词里写明 swap 的用法（LLM 才知道交换 ≠ 替换）")
    void promptDocumentsSwap() {
        String prompt = EditIntentRules.buildPrompt(request("交换颐和园和国家博物馆的位置"));

        assertThat(prompt).contains("swap");
        assertThat(prompt).contains("交换");
    }

    // ==================== 工具 ====================

    private static EditIntent parse(String text) {
        return EditIntentRules.parse(request(text));
    }

    private static EditIntentRequest request(String rawInput) {
        EditIntentRequest req = new EditIntentRequest();
        req.setRawInput(rawInput);
        req.setCity("北京");
        req.setActivities(List.of(
                Map.of("poi_name", "颐和园", "day", 1),
                Map.of("poi_name", "国家博物馆", "day", 1),
                Map.of("poi_name", "故宫", "day", 2)));
        req.setRound(1);
        return req;
    }
}
