package com.tripplanner.plan.agent;

import com.tripplanner.plan.constant.TripPace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 负向偏好在规划层落地的测试（1.37.0）
 *
 * <p>覆盖：提示词负向偏好硬约束块与规则 5 动态改写、
 * {@code enforceAvoidStep} 违例活动替换/删除、无 avoid 时零开销 no-op。</p>
 */
class AvoidEnforcementTest {

    private final TripPlanningAgent agent = new TripPlanningAgent(null, null, null, null, null);

    private static Map<String, Object> visit(String name, String type) {
        Map<String, Object> a = new HashMap<>();
        a.put("day", 1);
        a.put("type", type == null ? "visit" : type);
        a.put("name", name);
        a.put("startTime", "09:00");
        a.put("durationMin", 90);
        return a;
    }

    private static PlanningContext ctx(String rawInput, AvoidSpec avoid, List<Map<String, Object>> places) {
        return ctx("北京", rawInput, avoid, places);
    }

    private static PlanningContext ctx(String city, String rawInput, AvoidSpec avoid,
                                       List<Map<String, Object>> places) {
        return new PlanningContext(rawInput, places, List.of(), "2026-10-01", "2026-10-03",
                city, TripPace.MODERATE, false, null, null, avoid);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> enforceAvoid(List<Map<String, Object>> acts, PlanningContext c)
            throws Exception {
        Method m = TripPlanningAgent.class.getDeclaredMethod("enforceAvoidStep",
                List.class, PlanningContext.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(agent, acts, c);
    }

    private String prompt(AvoidSpec avoid) throws Exception {
        Method m = TripPlanningAgent.class.getDeclaredMethod("buildItineraryPrompt",
                String.class, List.class, List.class, String.class, String.class,
                String.class, String.class, TripPace.class, VariantSpec.class, AvoidSpec.class);
        m.setAccessible(true);
        String out = (String) m.invoke(agent, "我不喜欢博物馆，想看长城", List.of(), List.of(),
                "2026-10-01", "2026-10-03", "无", "北京", TripPace.MODERATE,
                VariantSpec.nonVariant(), avoid);
        return out;
    }

    @Test
    @DisplayName("提示词 - 存在负向偏好 - 追加硬约束块并改写规则5")
    void prompt_withAvoid_appendsBlockAndRewritesRule5() throws Exception {
        AvoidSpec avoid = AvoidSpec.fromRawInput("我不喜欢博物馆");
        String out = prompt(avoid);
        assertThat(out).contains("=== 负向偏好（用户不喜欢，硬约束）===");
        assertThat(out).contains("博物馆/纪念馆/展览馆等文博展馆类");
        assertThat(out).contains("负向偏好」中列出的类别禁止再用于补景点");
    }

    @Test
    @DisplayName("提示词 - 无负向偏好 - 不追加负向块")
    void prompt_withoutAvoid_hasNoAvoidBlock() throws Exception {
        String out = prompt(AvoidSpec.EMPTY);
        assertThat(out).doesNotContain("=== 负向偏好（用户不喜欢，硬约束）===");
        assertThat(out).doesNotContain("负向偏好」中列出的类别禁止再用于补景点");
    }

    @Test
    @DisplayName("负向清洗 - 违例游览活动被替换或删除 - 餐次不受影响")
    void enforceAvoid_dropsMuseumKeepsMeals() throws Exception {
        List<Map<String, Object>> acts = new ArrayList<>(List.of(
                visit("中国国家博物馆", "museum"),
                visit("颐和园", "scenic"),
                visit("午餐·全聚德", "meal")));
        AvoidSpec avoid = AvoidSpec.fromRawInput("我不喜欢博物馆，想看长城");
        List<Map<String, Object>> out = enforceAvoid(acts, ctx("我不喜欢博物馆，想看长城", avoid, null));

        assertThat(out).extracting(a -> String.valueOf(a.get("name")))
                .noneMatch(n -> AvoidSpec.categoryOf(n) != null && AvoidSpec.categoryOf(n).equals("museum"))
                .contains("午餐·全聚德");
        assertThat(out).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("负向清洗 - 违例活动替换为池中合规地点 - 池中无博物馆类")
    void enforceAvoid_replacesWithCleanCandidate() throws Exception {
        List<Map<String, Object>> acts = new ArrayList<>(List.of(
                visit("首都博物馆", "museum"),
                visit("八达岭长城", "scenic")));
        AvoidSpec avoid = AvoidSpec.of(List.of("museum"));
        List<Map<String, Object>> out = enforceAvoid(acts, ctx("不喜欢博物馆", avoid, List.of()));

        assertThat(out).extracting(a -> String.valueOf(a.get("name")))
                .containsExactly("故宫", "八达岭长城");
        assertThat(out).extracting(a -> String.valueOf(a.get("name")))
                .noneMatch(n -> "museum".equals(AvoidSpec.categoryOf(n)));
    }

    @Test
    @DisplayName("负向清洗 - 无候选可换 - 剔除违例活动且保留其他活动")
    void enforceAvoid_removesWhenNoCandidate() throws Exception {
        // 无静态候选池且 POI 检索不可用 → pickNextPlace 返回 null → 直接剔除
        List<Map<String, Object>> acts = new ArrayList<>(List.of(
                visit("当地博物馆", "museum"),
                visit("古城墙", "scenic")));
        AvoidSpec avoid = AvoidSpec.of(List.of("museum"));
        List<Map<String, Object>> out = enforceAvoid(acts,
                ctx("某地", "我不喜欢博物馆", avoid, List.of()));

        assertThat(out).extracting(a -> String.valueOf(a.get("name"))).containsExactly("古城墙");
    }

    @Test
    @DisplayName("负向清洗 - 无 avoid - 零开销原样返回（同一引用）")
    void enforceAvoid_withoutAvoid_returnsSameInstance() throws Exception {
        List<Map<String, Object>> acts = new ArrayList<>(List.of(
                visit("中国国家博物馆", "museum"),
                visit("午餐·全聚德", "meal")));
        List<Map<String, Object>> out = enforceAvoid(acts, ctx("去北京玩三天", AvoidSpec.EMPTY, null));
        assertThat(out).isSameAs(acts);
    }

    @Test
    @DisplayName("负向清洗 - 点名保留例外 - 原文点名的博物馆不被剔除")
    void enforceAvoid_rawInputMentionedMuseumKept() throws Exception {
        String raw = "我不喜欢博物馆，但要去中国国家博物馆";
        List<Map<String, Object>> acts = new ArrayList<>(List.of(
                visit("中国国家博物馆", "museum"),
                visit("首都博物馆", "museum")));
        List<Map<String, Object>> out = enforceAvoid(acts, ctx(raw, AvoidSpec.fromRawInput(raw), List.of()));

        assertThat(out).extracting(a -> String.valueOf(a.get("name")))
                .contains("中国国家博物馆")
                .doesNotContain("首都博物馆");
    }
}
