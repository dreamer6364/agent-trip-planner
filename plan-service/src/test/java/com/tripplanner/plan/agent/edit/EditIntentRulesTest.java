package com.tripplanner.plan.agent.edit;

import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 改稿意图的规则解析守卫（v1.41.0 功能 2）。
 *
 * <p>规则是 LLM 不可用时的兜底，也是"这个功能在没网/没 key 时到底还能不能用"的底线。
 * 断言全部指向<b>解析结果</b>（动作、目标名、天数），不指向正则长什么样 ——
 * 重构正则不该让用例失败，解析错了才该失败。
 */
class EditIntentRulesTest {

    // ==================== 四类动作 ====================

    @Test
    @DisplayName("TC-01 替换：把故宫换成颐和园")
    void parsesReplace() {
        EditIntent it = parse("把故宫换成颐和园");

        assertThat(it.getAction()).isEqualTo("replace");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getNewName()).isEqualTo("颐和园");
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-02 替换的其它说法：改为 / 替换为 / 不带「把」")
    void parsesReplaceVariants() {
        assertThat(parse("故宫改为颐和园").getAction()).isEqualTo("replace");
        assertThat(parse("第二天把恭王府替换为雍和宫").getNewName()).isEqualTo("雍和宫");
        assertThat(parse("天坛改成北海公园").getTargetName()).isEqualTo("天坛");
    }

    @Test
    @DisplayName("TC-03 删除：去掉 / 不要 / 删掉")
    void parsesRemove() {
        assertThat(parse("去掉恭王府").getAction()).isEqualTo("remove");
        assertThat(parse("不要八达岭长城").getTargetName()).isEqualTo("八达岭长城");
        assertThat(parse("删掉第二天下午的798艺术区").getAction()).isEqualTo("remove");
    }

    @Test
    @DisplayName("TC-04 新增：加个咖啡馆 / 增加一个博物馆")
    void parsesAdd() {
        EditIntent it = parse("加个咖啡馆");

        assertThat(it.getAction()).isEqualTo("add");
        assertThat(it.getNewName()).isEqualTo("咖啡馆");
        assertThat(it.isComplete()).isTrue();
        assertThat(parse("增加一个博物馆").getNewName()).isEqualTo("博物馆");
    }

    @Test
    @DisplayName("TC-05 诊断：只说太赶/太满 → diagnose（不猜魔法比例）")
    void parsesDiagnose() {
        EditIntent it = parse("第二天下午太赶了");

        assertThat(it.getAction()).isEqualTo("diagnose");
        assertThat(it.getDay()).isEqualTo(2);
        assertThat(it.getTimeOfDay()).isEqualTo("afternoon");
        assertThat(it.isComplete()).isTrue();
        assertThat(it.getDurationMin()).isNull();
        assertThat(it.getTargetName()).isNull();

        // 没提哪天也要能诊断（由落地侧挑最满的一天）
        EditIntent noDay = parse("太满了");
        assertThat(noDay.getAction()).isEqualTo("diagnose");
        assertThat(noDay.getDay()).isNull();
        assertThat(noDay.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-05b 给了时长仍是 retime：诊断不抢明确指令的活")
    void explicitDurationStaysRetime() {
        EditIntent it = parse("第二天下午太赶了，故宫延长两小时");

        assertThat(it.getAction()).isEqualTo("retime");
        assertThat(it.getDurationMin()).isEqualTo(120);

        EditIntent dur = parse("故宫延长两小时");
        assertThat(dur.getAction()).isEqualTo("retime");
        assertThat(dur.getDurationMin()).isEqualTo(120);
    }

    @Test
    @DisplayName("TC-06 认不出时不硬猜：返回不完整意图，而不是随便给个动作")
    void unknownReturnsIncompleteIntent() {
        EditIntent it = parse("今天天气不错");

        assertThat(it.getAction()).isNull();
        assertThat(it.isComplete()).isFalse();
        assertThat(it.getNotice()).isNotBlank();
        assertThat(it.getConfidence()).isEqualTo(0.0);
    }

    // ==================== 槽位 ====================

    @Test
    @DisplayName("TC-07 天数：中文与阿拉伯数字都要认（第二天 / 第3天）")
    void parsesDay() {
        assertThat(parse("第二天把故宫换成颐和园").getDay()).isEqualTo(2);
        assertThat(parse("第3天去掉恭王府").getDay()).isEqualTo(3);
        assertThat(parse("第十天加个公园").getDay()).isEqualTo(10);
        assertThat(parse("把故宫换成颐和园").getDay()).isNull();
    }

    @Test
    @DisplayName("TC-08 时段：上午/下午/晚上映射到 morning/afternoon/evening")
    void parsesTimeOfDay() {
        assertThat(parse("第二天上午把故宫换成颐和园").getTimeOfDay()).isEqualTo("morning");
        assertThat(parse("下午去掉恭王府").getTimeOfDay()).isEqualTo("afternoon");
        assertThat(parse("晚上加个夜市").getTimeOfDay()).isEqualTo("evening");
    }

    @Test
    @DisplayName("TC-09 时长：小时与分钟都换成分钟")
    void parsesDuration() {
        assertThat(parse("故宫待 2 小时").getDurationMin()).isEqualTo(120);
        assertThat(parse("故宫只留 90 分钟").getDurationMin()).isEqualTo(90);
        assertThat(parse("故宫延长 1.5 个小时").getDurationMin()).isEqualTo(90);
    }

    @Test
    @DisplayName("TC-10 名字尾部语气词要剥掉（加个咖啡馆吧 → 咖啡馆）")
    void stripsTrailingParticles() {
        assertThat(parse("加个咖啡馆吧").getNewName()).isEqualTo("咖啡馆");
        assertThat(parse("去掉恭王府了").getTargetName()).isEqualTo("恭王府");
    }

    // ==================== 活动名消歧 ====================

    @Test
    @DisplayName("TC-11 相等/前缀优先；包含匹配仅在唯一命中时补全（口语简称）")
    void activityNameMatchingIsNotSubstring() {
        List<Map<String, Object>> acts = List.of(
                Map.of("poi_name", "中国丝绸博物馆", "day", 1),
                Map.of("poi_name", "故宫", "day", 1));

        assertThat(EditIntentRules.matchActivityName(acts, "中国丝绸博物馆")).isEqualTo("中国丝绸博物馆");
        assertThat(EditIntentRules.matchActivityName(acts, "故宫")).isEqualTo("故宫");
        // 只有一个候选含「博物馆」时，口语简称应补全成行程里的真实全名（v1.62.0）
        assertThat(EditIntentRules.matchActivityName(List.of(Map.of("poi_name", "警察局博物馆", "day", 1)),
                "博物馆")).isEqualTo("警察局博物馆");
        // 多个候选都含「博物馆」时不替用户猜，交回来说清楚
        assertThat(EditIntentRules.matchActivityName(List.of(
                Map.of("poi_name", "中国丝绸博物馆", "day", 1),
                Map.of("poi_name", "警察局博物馆", "day", 2)), "博物馆")).isNull();
        assertThat(EditIntentRules.matchActivityName(null, "故宫")).isNull();
        assertThat(EditIntentRules.matchActivityName(acts, null)).isNull();
    }

    // ==================== LLM 输出解析 ====================

    @Test
    @DisplayName("TC-12 未知动作不能流到落地侧（返回 null 让调用方走兜底）")
    void rejectsUnknownActionFromLlm() throws Exception {
        String json = "{\"action\":\"nuke\",\"targetName\":\"故宫\"}";
        assertThat(EditIntentRules.fromJson(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(json), "原文")).isNull();
    }

    @Test
    @DisplayName("TC-13 LLM JSON 正常解析")
    void parsesLlmJson() throws Exception {
        String json = "{\"action\":\"replace\",\"targetName\":\"故宫\",\"newName\":\"颐和园\","
                + "\"day\":2,\"timeOfDay\":\"afternoon\",\"confidence\":0.9,\"summary\":\"换一下\"}";
        EditIntent it = EditIntentRules.fromJson(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(json), "把故宫换成颐和园");

        assertThat(it).isNotNull();
        assertThat(it.getAction()).isEqualTo("replace");
        assertThat(it.getNewName()).isEqualTo("颐和园");
        assertThat(it.getDay()).isEqualTo(2);
        assertThat(it.isFallback()).isFalse();
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-14 LLM 也可以给 diagnose（抱怨赶/满时提示词要求走诊断）")
    void parsesDiagnoseFromLlm() throws Exception {
        String json = "{\"action\":\"diagnose\",\"day\":2,\"confidence\":0.85,"
                + "\"summary\":\"第二天安排太满\"}";
        EditIntent it = EditIntentRules.fromJson(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(json), "第二天太满了");

        assertThat(it).isNotNull();
        assertThat(it.getAction()).isEqualTo("diagnose");
        assertThat(it.isComplete()).isTrue();
        assertThat(it.getSummary()).isEqualTo("第二天安排太满");
    }

    @Test
    @DisplayName("TC-15 提示词里写明 diagnose 的用法（LLM 才知道该走诊断）")
    void promptDocumentsDiagnose() {
        com.tripplanner.plan.dto.request.EditIntentRequest req =
                new com.tripplanner.plan.dto.request.EditIntentRequest();
        req.setRawInput("太赶了");
        String prompt = EditIntentRules.buildPrompt(req);

        assertThat(prompt).contains("diagnose");
        assertThat(prompt).contains("算负荷");
    }

    @Test
    @DisplayName("TC-16 move：把景点挪到另一天，day 是目的地、sourceDay 是来源")
    void parsesMoveAcrossDays() {
        EditIntent it = parse("把第三天的故宫移到第一天");

        assertThat(it.getAction()).isEqualTo("move");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getSourceDay()).isEqualTo(3);
        assertThat(it.getDay()).isEqualTo(1);
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-17 move：只改时段时 day 为空、timeOfDay 是目的地")
    void parsesMoveToTimeOfDay() {
        EditIntent it = parse("把颐和园挪到下午");

        assertThat(it.getAction()).isEqualTo("move");
        assertThat(it.getTargetName()).isEqualTo("颐和园");
        assertThat(it.getDay()).isNull();
        assertThat(it.getTimeOfDay()).isEqualTo("afternoon");
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-18 shift：提前半小时是开始时刻 -30 分钟，不是游览时长")
    void parsesShiftEarlier() {
        EditIntent it = parse("故宫提前半小时");

        assertThat(it.getAction()).isEqualTo("shift");
        assertThat(it.getTargetName()).isEqualTo("故宫");
        assertThat(it.getShiftMin()).isEqualTo(-30);
        assertThat(it.getDurationMin()).isNull();
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-19 shift：整天推迟一小时，targetName 为空、day 是作用范围")
    void parsesWholeDayShift() {
        EditIntent it = parse("第二天整体推迟一小时");

        assertThat(it.getAction()).isEqualTo("shift");
        assertThat(it.getTargetName()).isNull();
        assertThat(it.getDay()).isEqualTo(2);
        assertThat(it.getShiftMin()).isEqualTo(60);
        assertThat(it.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-20 undo：撤销上一步 / 回到指定版本")
    void parsesUndo() {
        EditIntent undo = parse("撤销上一步");
        assertThat(undo.getAction()).isEqualTo("undo");
        assertThat(undo.getVersionNum()).isNull();
        assertThat(undo.isComplete()).isTrue();

        EditIntent restore = parse("恢复到 v3");
        assertThat(restore.getAction()).isEqualTo("undo");
        assertThat(restore.getVersionNum()).isEqualTo(3);
        assertThat(restore.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-21 LLM JSON：move/shift/undo 的新字段能读出来")
    void parsesNewActionsFromLlm() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        EditIntent move = EditIntentRules.fromJson(mapper.readTree(
                "{\"action\":\"move\",\"targetName\":\"故宫\",\"sourceDay\":3,\"day\":1}"), "把第三天的故宫移到第一天");
        assertThat(move.getSourceDay()).isEqualTo(3);
        assertThat(move.getDay()).isEqualTo(1);

        EditIntent shift = EditIntentRules.fromJson(mapper.readTree(
                "{\"action\":\"shift\",\"targetName\":\"故宫\",\"shiftMin\":-30}"), "故宫提前半小时");
        assertThat(shift.getShiftMin()).isEqualTo(-30);

        EditIntent undo = EditIntentRules.fromJson(mapper.readTree(
                "{\"action\":\"undo\",\"versionNum\":3}"), "恢复到 v3");
        assertThat(undo.getVersionNum()).isEqualTo(3);
    }

    @Test
    @DisplayName("TC-22 提示词包含 move/shift/undo，避免 LLM 只会旧七种")
    void promptDocumentsNewActions() {
        com.tripplanner.plan.dto.request.EditIntentRequest req =
                new com.tripplanner.plan.dto.request.EditIntentRequest();
        req.setRawInput("把颐和园挪到第三天");
        String prompt = EditIntentRules.buildPrompt(req);

        assertThat(prompt).contains("十种", "move", "shift", "undo", "sourceDay", "shiftMin", "versionNum");
    }

    @Test
    @DisplayName("TC-23 已落地记忆进入改稿提示词，且标明不要重复执行")
    void promptCarriesMemories() {
        EditIntentRequest req = new EditIntentRequest();
        req.setRawInput("把刚才那个改回来");
        req.setMemories(List.of("把故宫换成了颐和园"));
        String prompt = EditIntentRules.buildPrompt(req);

        assertThat(prompt).contains("已记住的历史改动");
        assertThat(prompt).contains("把故宫换成了颐和园");
        assertThat(prompt).contains("不要重复执行");
    }

    // ==================== 工具 ====================

    private static EditIntent parse(String text) {
        EditIntentRequest req = new EditIntentRequest();
        req.setRawInput(text);
        req.setCity("北京");
        req.setActivities(List.of(
                Map.of("poi_name", "故宫", "day", 1),
                Map.of("poi_name", "恭王府", "day", 2),
                Map.of("poi_name", "798艺术区", "day", 2)));
        return EditIntentRules.parse(req);
    }
}
