package com.tripplanner.plan.agent.clarify;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.plan.dto.request.ClarifyAnswer;
import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.response.ClarifyCandidate;
import com.tripplanner.plan.dto.response.ClarifyQuestion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-059 / v1.39.0 守卫：模糊需求澄清的纯逻辑层。
 *
 * <p>这里每一条断言都指向"事实"而不是实现细节：真的解析、真的去重、真的合并。
 * 反向验证时把这层退化掉，下面的用例必须如实变红。
 */
@DisplayName("模糊需求澄清 · 纯逻辑层")
class ClarifySupportTest {

    // ------------------------------------------------------------------ 提示词

    @Test
    @DisplayName("TC-01 提示词必须带上用户的原始描述（否则 LLM 无从判断他要什么）")
    void promptCarriesRawInput() {
        ClarifyRequest req = base();
        req.setRawInput("想找个安静点的古镇，走走停停");

        assertThat(ClarifySupport.buildPrompt(req)).contains("想找个安静点的古镇，走走停停");
    }

    @Test
    @DisplayName("TC-02 第 2 轮起必须带上已选景点与作答，并要求收窄（否则每轮都是从头再猜）")
    void promptCarriesPriorChoicesOnLaterRounds() {
        ClarifyRequest req = base();
        req.setRound(2);
        req.setSelected(List.of("西湖", "灵隐寺"));
        req.setAnswers(List.of(new ClarifyAnswer("q1", "节奏？", "适中", null),
                new ClarifyAnswer("q2", "还有别的吗", null, "不要爬山的")));

        String prompt = ClarifySupport.buildPrompt(req);
        assertThat(prompt).contains("第 2 轮").contains("收窄");
        assertThat(prompt).contains("西湖").contains("灵隐寺");
        assertThat(prompt).contains("适中").contains("不要爬山的");
    }

    @Test
    @DisplayName("TC-03 第 1 轮不得出现「第 N 轮」措辞（没有上一轮可收窄）")
    void firstRoundHasNoRefinementWording() {
        String prompt = ClarifySupport.buildPrompt(base());
        assertThat(prompt).doesNotContain("轮澄清");
    }

    @Test
    @DisplayName("TC-04 排除名单必须写进提示词（用户点了换一批，名字不能再出现）")
    void promptCarriesExclusions() {
        ClarifyRequest req = base();
        req.setExclude(List.of("宋城", "西溪湿地"));

        assertThat(ClarifySupport.buildPrompt(req))
                .contains("宋城").contains("西溪湿地").contains("换一批");
    }

    @Test
    @DisplayName("TC-05 提示词里的候选条数上限与请求一致")
    void promptUsesRequestedLimit() {
        ClarifyRequest req = base();
        req.setLimit(4);

        assertThat(ClarifySupport.buildPrompt(req)).contains("候选景点 4 个");
    }

    // ------------------------------------------------------------------ JSON 解析

    @Test
    @DisplayName("TC-06 裸 JSON 能解析")
    void parsesPlainJson() {
        JsonNode node = ClarifySupport.extractJsonObject(
                "{\"city\":\"杭州\",\"candidates\":[{\"name\":\"西湖\"}]}");
        assertThat(node).isNotNull();
        assertThat(node.get("city").asText()).isEqualTo("杭州");
    }

    @Test
    @DisplayName("TC-07 markdown 代码围栏能剥掉")
    void stripsMarkdownFence() {
        JsonNode node = ClarifySupport.extractJsonObject(
                "```json\n{\"city\":\"杭州\",\"candidates\":[{\"name\":\"西湖\"}]}\n```");
        assertThat(node).isNotNull();
        assertThat(node.get("city").asText()).isEqualTo("杭州");
    }

    @Test
    @DisplayName("TC-08 JSON 前后夹带寒暄时仍能抠出对象")
    void slicesObjectFromProse() {
        JsonNode node = ClarifySupport.extractJsonObject(
                "好的，我理解你的需求。\n{\"city\":\"苏州\",\"candidates\":[{\"name\":\"拙政园\"}]}\n希望对你有帮助！");
        assertThat(node).isNotNull();
        assertThat(node.get("city").asText()).isEqualTo("苏州");
    }

    @Test
    @DisplayName("TC-09 字符串里的花括号不能被当成 JSON 边界（reason 写个 { 就断掉是最常见的坑）")
    void bracesInsideStringsDoNotBreakSlicing() {
        String json = "{\"candidates\":[{\"name\":\"A\",\"reason\":\"形如{a}的布局\"}]}";
        JsonNode node = ClarifySupport.extractJsonObject("前缀 " + json + " 后缀");
        assertThat(node).isNotNull();
        assertThat(node.get("candidates").get(0).get("reason").asText()).isEqualTo("形如{a}的布局");
    }

    @Test
    @DisplayName("TC-09b 开头有寒暄、结尾又跟了第二个块时只取第一个（粘一起就是非法 JSON）")
    void takesFirstObjectWhenTrailingBlockExists() {
        // 注意：Jackson 的 readTree 对**尾部**多余内容是宽松的（实测直接返回第一个对象），
        // 所以"只有后缀"的场景走不到切片分支；必须同时有前缀才会真的考验切片逻辑。
        JsonNode node = ClarifySupport.extractJsonObject(
                "好的，参考如下：\n{\"city\":\"杭州\",\"candidates\":[{\"name\":\"西湖\"}]}\n补充参考：{\"questions\":[]}");
        assertThat(node).isNotNull();
        assertThat(node.get("city").asText()).isEqualTo("杭州");
        assertThat(node.has("questions")).isFalse();
    }

    @Test
    @DisplayName("TC-09c 开头有引导语、结尾的说明里带花括号时，不能把解释文字一起吞进来")
    void trailingBraceProseIsExcluded() {
        JsonNode node = ClarifySupport.extractJsonObject(
                "说明：\n{\"city\":\"苏州\",\"candidates\":[{\"name\":\"拙政园\"}]}\n（若不合适请告诉我 {我会重新推荐}）");
        assertThat(node).isNotNull();
        assertThat(node.get("city").asText()).isEqualTo("苏州");
    }

    @Test
    @DisplayName("TC-10 根本没有 JSON 时返回 null（调用方据此走降级，不能返回空壳骗自己）")
    void returnsNullWhenNoJson() {
        assertThat(ClarifySupport.extractJsonObject("抱歉，我无法理解这个需求")).isNull();
        assertThat(ClarifySupport.extractJsonObject("")).isNull();
        assertThat(ClarifySupport.extractJsonObject(null)).isNull();
    }

    // ------------------------------------------------------------------ 候选解析

    @Test
    @DisplayName("TC-11 候选解析：字段齐全时原样落到 DTO")
    void parsesCandidates() {
        JsonNode root = ClarifySupport.extractJsonObject("""
                {"candidates":[
                  {"name":"西溪湿地","category":"park","reason":"人少安静","tags":["安静","自然"],"durationMin":120},
                  {"name":"良渚古城","category":"museum","reason":"适合慢逛","tags":["文化"],"durationMin":"150"}
                ]}""");
        List<ClarifyCandidate> list = ClarifySupport.parseCandidates(root, 6);

        assertThat(list).hasSize(2);
        assertThat(list.get(0).getName()).isEqualTo("西溪湿地");
        assertThat(list.get(0).getTags()).containsExactly("安静", "自然");
        assertThat(list.get(0).getDurationMin()).isEqualTo(120);
        // LLM 常把数字写成字符串，必须能兜住
        assertThat(list.get(1).getDurationMin()).isEqualTo(150);
        assertThat(list.get(0).getSource()).isEqualTo("llm");
    }

    @Test
    @DisplayName("TC-12 缺名字的候选直接丢弃（没有名字用户没法选）")
    void skipsNamelessCandidates() {
        JsonNode root = ClarifySupport.extractJsonObject(
                "{\"candidates\":[{\"reason\":\"很好\"},{\"name\":\"有名字的\"}]}");
        List<ClarifyCandidate> list = ClarifySupport.parseCandidates(root, 6);

        assertThat(list).hasSize(1);
        assertThat(list.get(0).getName()).isEqualTo("有名字的");
    }

    @Test
    @DisplayName("TC-13 停留时长被钳制在 10~1440 分钟，非数字回落到默认值")
    void clampsDuration() {
        JsonNode root = ClarifySupport.extractJsonObject("""
                {"candidates":[
                  {"name":"太小","durationMin":1},
                  {"name":"太大","durationMin":999999},
                  {"name":"非数字","durationMin":"abc"},
                  {"name":"缺省"}
                ]}""");
        List<ClarifyCandidate> list = ClarifySupport.parseCandidates(root, 10);

        assertThat(list).extracting(ClarifyCandidate::getDurationMin)
                .containsExactly(10, 1440, 90, 90);
    }

    @Test
    @DisplayName("TC-14 候选数量按 limit 截断")
    void capsCandidateCount() {
        StringBuilder sb = new StringBuilder("{\"candidates\":[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"景点").append(i).append("\"}");
        }
        sb.append("]}");
        JsonNode root = ClarifySupport.extractJsonObject(sb.toString());
        assertThat(root).as("测试自身构造的 JSON 必须合法").isNotNull();

        assertThat(ClarifySupport.parseCandidates(root, 3)).hasSize(3);
    }

    // ------------------------------------------------------------------ 问题 / 槽位

    @Test
    @DisplayName("TC-15 澄清问题：最多 3 个，缺文本的丢弃，恒允许自由补充")
    void parsesQuestions() {
        JsonNode root = ClarifySupport.extractJsonObject("""
                {"questions":[
                  {"id":"q1","prompt":"预算？","options":["省","正常"]},
                  {"id":"q2","prompt":"节奏？","options":["紧","松"]},
                  {"id":"q3","prompt":"同行人？","options":["一人","多人"]},
                  {"id":"q4","prompt":"超额的？","options":["x"]},
                  {"prompt":"没 id 但有问题"}
                ]}""");
        List<ClarifyQuestion> qs = ClarifySupport.parseQuestions(root);

        assertThat(qs).hasSize(3);
        assertThat(qs.get(0).getId()).isEqualTo("q1");
        assertThat(qs.get(0).getOptions()).containsExactly("省", "正常");
        assertThat(qs).allMatch(ClarifyQuestion::isAllowFreeText);
    }

    @Test
    @DisplayName("TC-16 槽位与缺失项解析（自动补 id 的问题也要有 id）")
    void parsesSlotsAndMissing() {
        JsonNode root = ClarifySupport.extractJsonObject("""
                {"slots":{"theme":"古镇","budget":3000,"companion":["父母"]},
                 "missing":["出行日期"],
                 "questions":[{"prompt":"节奏？","options":["紧","松"]}]}""");

        Map<String, Object> slots = ClarifySupport.parseSlots(root);
        assertThat(slots).containsEntry("theme", "古镇");
        assertThat(((Number) slots.get("budget")).intValue()).isEqualTo(3000);
        assertThat(slots.get("companion")).isEqualTo(List.of("父母"));
        assertThat(ClarifySupport.parseMissing(root)).containsExactly("出行日期");
        assertThat(ClarifySupport.parseQuestions(root).get(0).getId()).isEqualTo("q1");
    }

    // ------------------------------------------------------------------ 收敛

    @Test
    @DisplayName("TC-17 去重与排除走归一化比较（「西湖 风景区」和「西湖」是同一个地方）")
    void dedupeUsesNormalizedNames() {
        List<ClarifyCandidate> input = List.of(
                candidate("西湖风景区"), candidate("西湖"),
                candidate("灵隐寺"), candidate("西溪湿地"));

        List<ClarifyCandidate> out = ClarifySupport.dedupeExclude(input, List.of("西溪湿地"), 10);

        assertThat(out).extracting(ClarifyCandidate::getName)
                .containsExactly("西湖风景区", "灵隐寺");
    }

    @Test
    @DisplayName("TC-17b 归一化只剥行政后缀：有实义的词必须保留（否则中山公园会被并进中山）")
    void normalizationKeepsMeaningfulWords() {
        List<ClarifyCandidate> input = List.of(
                candidate("中山公园"), candidate("中山"), candidate("中国丝绸博物馆"), candidate("博物馆"));

        List<ClarifyCandidate> out = ClarifySupport.dedupeExclude(input, List.of(), 10);

        assertThat(out).extracting(ClarifyCandidate::getName)
                .containsExactly("中山公园", "中山", "中国丝绸博物馆", "博物馆");
        assertThat(ClarifySupport.normalizeName("西湖 风景区")).isEqualTo(ClarifySupport.normalizeName("西湖"));
    }

    @Test
    @DisplayName("TC-18 排除名单本身也要归一化（带空格的排除项不能失效）")
    void exclusionIsNormalizedToo() {
        List<ClarifyCandidate> input = List.of(candidate("宋城"), candidate("灵隐寺"));
        List<ClarifyCandidate> out = ClarifySupport.dedupeExclude(input, List.of(" 宋城 "), 10);

        assertThat(out).extracting(ClarifyCandidate::getName).containsExactly("灵隐寺");
    }

    @Test
    @DisplayName("TC-19 收敛后不超过 limit")
    void dedupeRespectsLimit() {
        List<ClarifyCandidate> input = List.of(
                candidate("A"), candidate("B"), candidate("C"), candidate("D"));

        assertThat(ClarifySupport.dedupeExclude(input, List.of(), 2)).hasSize(2);
    }

    // ------------------------------------------------------------------ 已点名剔除

    @Test
    @DisplayName("TC-24 描述里已点名的景点从候选剔除（「西湖」能剔掉候选「西湖风景区」）")
    void excludesCandidatesMentionedInRawInput() {
        List<ClarifyCandidate> input = List.of(
                candidate("西湖风景区"), candidate("灵隐寺"), candidate("西溪湿地"));

        List<ClarifyCandidate> out = ClarifySupport.excludeMentionedByText(input, "我想去西湖，再逛逛");

        assertThat(out).extracting(ClarifyCandidate::getName)
                .containsExactly("灵隐寺", "西溪湿地");
        assertThat(out).extracting(ClarifyCandidate::getName).doesNotContain("西湖风景区");
    }

    @Test
    @DisplayName("TC-24b 描述里没提的候选不被误杀；空描述原样返回（不剔）")
    void keepsUnmentionedAndBlankInput() {
        List<ClarifyCandidate> input = List.of(candidate("故宫"), candidate("长城"));

        assertThat(ClarifySupport.excludeMentionedByText(input, "杭州三日游"))
                .extracting(ClarifyCandidate::getName).containsExactly("故宫", "长城");
        assertThat(ClarifySupport.excludeMentionedByText(input, "   "))
                .extracting(ClarifyCandidate::getName).containsExactly("故宫", "长城");
    }

    // ------------------------------------------------------------------ POI 回填

    @Test
    @DisplayName("TC-20 有坐标的 POI 才置 poiMatched，并把地址/评分/时长并回来")
    void appliesPoiDetailWhenCoordsPresent() {
        ClarifyCandidate c = candidate("西溪湿地");
        ClarifySupport.applyPoiDetail(c, Map.of(
                "name", "西溪湿地", "lat", 30.26, "lng", 120.06,
                "address", "杭州市西湖区", "rating", 4.5,
                "preferredDurationMin", 180, "type", "park"));

        assertThat(c.isPoiMatched()).isTrue();
        assertThat(c.getLat()).isEqualTo(30.26);
        assertThat(c.getAddress()).isEqualTo("杭州市西湖区");
        assertThat(c.getRating()).isEqualTo(4.5);
        assertThat(c.getDurationMin()).isEqualTo(180);
        // source 记录"候选是谁给的"，回填不改变来源；是否匹配上由 poiMatched 单独表达
        assertThat(c.getSource()).isEqualTo("llm");
    }

    @Test
    @DisplayName("TC-20b POI 缺 type 字段仍要正常匹配（高德部分 POI 不回类别；判空漏了会 NPE 被逐条吞掉）")
    void missingTypeStillMatches() {
        ClarifyCandidate c = candidate("某景点");
        ClarifySupport.applyPoiDetail(c, Map.of("name", "某景点", "lat", 30.1, "lng", 120.1, "address", "某路"));

        assertThat(c.isPoiMatched()).isTrue();
        assertThat(c.getCategory()).isEqualTo("scenic");
    }

    @Test
    @DisplayName("TC-21 没有坐标的 POI 不算匹配（不能把用户导航到不存在的点）")
    void doesNotMarkMatchedWithoutCoords() {
        ClarifyCandidate c = candidate("编造的景点");
        ClarifySupport.applyPoiDetail(c, Map.of("name", "编造的景点", "address", "某处"));

        assertThat(c.isPoiMatched()).isFalse();
        assertThat(c.getLat()).isNull();
        assertThat(c.getSource()).isEqualTo("llm");
    }

    // ------------------------------------------------------------------ 降级

    @Test
    @DisplayName("TC-22 降级关键词：剔除语气词与过短/过长片段")
    void extractsFallbackKeywords() {
        List<String> kws = ClarifySupport.fallbackKeywords(
                "我想 想去 一个安静的小镇，喜欢那种慢慢逛的感觉，最好有老街");

        assertThat(kws).isNotEmpty();
        assertThat(kws).doesNotContain("我想", "想去", "喜欢", "最好");
        assertThat(kws).allMatch(k -> k.length() >= 2 && k.length() <= 12);
    }

    @Test
    @DisplayName("TC-23 降级问题恒有 3 题且每题都有预设选项")
    void defaultQuestionsAreUsable() {
        List<ClarifyQuestion> qs = ClarifySupport.defaultQuestions();

        assertThat(qs).hasSize(3);
        assertThat(qs).allSatisfy(q -> {
            assertThat(q.getPrompt()).isNotBlank();
            assertThat(q.getOptions()).isNotEmpty();
            assertThat(q.isAllowFreeText()).isTrue();
        });
    }

    // ------------------------------------------------------------------ 城市识别（v1.40.1）

    @Test
    @DisplayName("TC-33 从描述里认出城市：'我想去北京 想看历史文化' → 北京")
    void extractCityFromDescription() {
        assertThat(ClarifySupport.extractCity("我想去北京 想看历史文化")).isEqualTo("北京");
    }

    @Test
    @DisplayName("TC-34 描述里写了城市但没填城市框也能识别：'杭州西湖附近' → 杭州")
    void extractCityMixedText() {
        assertThat(ClarifySupport.extractCity("杭州西湖附近住哪方便")).isEqualTo("杭州");
    }

    @Test
    @DisplayName("TC-35 长名优先：'哈尔滨中央大街' 不应被更短的名字抢匹配")
    void extractCityPrefersLonger() {
        assertThat(ClarifySupport.extractCity("哈尔滨中央大街逛逛")).isEqualTo("哈尔滨");
    }

    @Test
    @DisplayName("TC-36 描述里没有可识别城市时返回空串（交给上层兜底，不瞎猜）")
    void extractCityReturnsBlankWhenUnknown() {
        assertThat(ClarifySupport.extractCity("想去海边玩两天")).isEmpty();
        assertThat(ClarifySupport.extractCity("   ")).isEmpty();
    }

    @Test
    @DisplayName("TC-37 内置地标库：已知城市给出代表性景点，未知城市返回空")
    void builtinLandmarksKnownAndUnknown() {
        assertThat(ClarifySupport.builtinLandmarks("北京")).contains("故宫博物院", "颐和园");
        assertThat(ClarifySupport.builtinLandmarks("杭州")).isNotEmpty();
        assertThat(ClarifySupport.builtinLandmarks("不存在的城市")).isEmpty();
        assertThat(ClarifySupport.builtinLandmarks("")).isEmpty();
    }

    // ------------------------------------------------------------------ 工具

    private static ClarifyRequest base() {
        ClarifyRequest req = new ClarifyRequest();
        req.setRawInput("想找个安静的地方");
        req.setCity("杭州");
        req.setRound(1);
        req.setLimit(6);
        return req;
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
