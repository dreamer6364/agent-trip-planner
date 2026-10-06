package com.tripplanner.plan.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 负向偏好（avoid）纯函数测试（1.37.0）
 *
 * <p>覆盖：原文负向表达归类（多分句/否决词）、excluded place 反推、类别/点名判定优先级、
 * 候选池原地剔除、token 往返（trip-service 透传安全）。</p>
 */
class AvoidSpecTest {

    private static Map<String, Object> place(String name, String type) {
        Map<String, Object> p = new HashMap<>();
        p.put("name", name);
        p.put("type", type);
        return p;
    }

    private static Map<String, Object> excludedPlace(String name, String type) {
        Map<String, Object> p = place(name, type);
        p.put("priority", "excluded");
        return p;
    }

    @Test
    @DisplayName("负向偏好解析 - 多个负向分句 - 归入对应类别")
    void fromRawInput_multiNegativeClauses_collectsCategories() {
        AvoidSpec spec = AvoidSpec.fromRawInput("我不喜欢博物馆，也不想去寺庙，还避开夜市");
        assertThat(spec.getCategories()).containsExactlyInAnyOrder("museum", "temple", "shopping");
        assertThat(spec.getNames()).isEmpty();
    }

    @Test
    @DisplayName("负向偏好解析 - 无负向表达 - 返回空规格")
    void fromRawInput_noNegativeClause_returnsEmpty() {
        assertThat(AvoidSpec.fromRawInput("去北京玩三天，想看长城和颐和园")).isEqualTo(AvoidSpec.EMPTY);
        assertThat(AvoidSpec.fromRawInput(null)).isEqualTo(AvoidSpec.EMPTY);
        assertThat(AvoidSpec.fromRawInput("  ")).isEqualTo(AvoidSpec.EMPTY);
    }

    @Test
    @DisplayName("负向偏好解析 - 否决词（必去/不得不去）- 不触发避免")
    void fromRawInput_vetoClause_notAvoided() {
        assertThat(AvoidSpec.fromRawInput("必去故宫博物院").isEmpty()).isTrue();
        assertThat(AvoidSpec.fromRawInput("不得不去国家博物馆").isEmpty()).isTrue();
        assertThat(AvoidSpec.fromRawInput("不喜欢博物馆，但必去故宫博物院").getCategories())
                .containsExactly("museum");
    }

    @Test
    @DisplayName("剔除判定 - 类别命中 - 按名称与 type 双通道识别")
    void shouldDrop_categoryHit_detectedByNameAndType() {
        AvoidSpec avoid = AvoidSpec.fromRawInput("我不喜欢博物馆，想看长城");
        assertThat(avoid.shouldDrop("中国国家博物馆", "museum", "去北京玩3天，我不喜欢博物馆"))
                .isTrue();
        assertThat(avoid.shouldDrop("北京科学中心", "scenic", "去北京玩3天，我不喜欢博物馆"))
                .isFalse();
        assertThat(avoid.shouldDrop("长城", "scenic", "去北京玩3天，我不喜欢博物馆，想看长城"))
                .isFalse();
    }

    @Test
    @DisplayName("剔除判定 - 原文点名保留 - 「不喜欢博物馆但必去故宫博物院」不被清洗")
    void shouldDrop_rawInputMentionedPlace_kept() {
        String raw = "我不喜欢博物馆，但必去故宫博物院";
        AvoidSpec avoid = AvoidSpec.fromRawInput(raw);
        assertThat(avoid.getCategories()).contains("museum");
        assertThat(avoid.shouldDrop("故宫博物院", "museum", raw)).isFalse();
    }

    @Test
    @DisplayName("剔除判定 - 点名排除无例外 - 优先级高于原文点名")
    void shouldDrop_namedExclusion_winsOverRawInputMention() {
        AvoidSpec fromPlaces = AvoidSpec.fromPlaces(List.of(excludedPlace("苏州博物馆", "museum")));
        AvoidSpec avoid = AvoidSpec.fromRawInput("苏州行程").merge(fromPlaces);
        assertThat(avoid.getNames()).containsExactly("苏州博物馆");
        assertThat(avoid.shouldDrop("苏州博物馆", "museum", "不去苏州博物馆")).isTrue();
        assertThat(avoid.shouldDrop("拙政园", "scenic", "不去苏州博物馆")).isFalse();
    }

    @Test
    @DisplayName("excluded place 收集 - type 与名称共同归类")
    void fromPlaces_excludedPriority_contributesTypeAndName() {
        AvoidSpec spec = AvoidSpec.fromPlaces(List.of(
                excludedPlace("苏州博物馆", "museum"),
                place("拙政园", "scenic")));
        assertThat(spec.getCategories()).contains("museum");
        assertThat(spec.getNames()).containsExactly("苏州博物馆");
    }

    @Test
    @DisplayName("token 往返 - 类别码与点名项可原样还原（跨服务透传）")
    void tokens_roundtrip_rebuildsSpec() {
        AvoidSpec origin = AvoidSpec.of(List.of("museum", "拙政园"));
        List<String> tokens = origin.toTokens();
        assertThat(tokens).contains("museum", "拙政园");
        AvoidSpec restored = AvoidSpec.of(tokens);
        assertThat(restored.getCategories()).isEqualTo(origin.getCategories());
        assertThat(restored.getNames()).isEqualTo(origin.getNames());
    }

    @Test
    @DisplayName("of - 中文类别名归入类别 - 长串按点名处理")
    void of_chineseCategoryMapped_restAsName() {
        AvoidSpec spec = AvoidSpec.of(List.of("博物馆", "夜市", "拙政园"));
        assertThat(spec.getCategories()).containsExactlyInAnyOrder("museum", "shopping");
        assertThat(spec.getNames()).containsExactly("拙政园");
    }

    @Test
    @DisplayName("候选池剔除 - 博物馆类出池、自然景观留存、原文点名保留")
    void removeFrom_pool_filtersAvoidedKeepsOthers() {
        String raw = "我不喜欢博物馆，但必去中国国家博物馆";
        AvoidSpec avoid = AvoidSpec.fromRawInput(raw);
        List<Map<String, Object>> pool = new ArrayList<>(List.of(
                place("中国国家博物馆", "museum"),
                place("首都博物馆", "museum"),
                place("颐和园", "scenic"),
                place("南锣鼓巷", "shopping")));
        avoid.removeFrom(pool, raw);
        assertThat(pool).extracting(p -> p.get("name"))
                .containsExactly("中国国家博物馆", "颐和园", "南锣鼓巷");
    }

    @Test
    @DisplayName("空规格 - 所有判定恒不避免（零开销 no-op）")
    void emptySpec_neverDrops() {
        assertThat(AvoidSpec.EMPTY.isEmpty()).isTrue();
        assertThat(AvoidSpec.EMPTY.shouldDrop("中国国家博物馆", "museum", "任意输入")).isFalse();
        assertThat(AvoidSpec.EMPTY.avoidsType("museum")).isFalse();
        assertThat(AvoidSpec.EMPTY.avoidsName("博物馆")).isFalse();
        List<Map<String, Object>> pool = new ArrayList<>(List.of(place("首都博物馆", "museum")));
        AvoidSpec.EMPTY.removeFrom(pool, "任意输入");
        assertThat(pool).hasSize(1);
    }

    @Test
    @DisplayName("负向偏好解析 - 非类别点名 - 截取触发词后的地名")
    void fromRawInput_namedPlaceCaptured_whenNotCategory() {
        assertThat(AvoidSpec.fromRawInput("去成都玩两天，不想去武侯祠").getNames())
                .containsExactly("武侯祠");
        assertThat(AvoidSpec.fromRawInput("苏州行程，避开寒山寺").getNames())
                .containsExactly("寒山寺");
        assertThat(AvoidSpec.fromRawInput("武侯祠不考虑").getNames())
                .containsExactly("武侯祠");
    }

    @Test
    @DisplayName("负向偏好解析 - 并列多个类别 - 全部命中")
    void fromRawInput_parallelCategories_allCollected() {
        AvoidSpec spec = AvoidSpec.fromRawInput("我不喜欢博物馆和商场，也不想去寺庙");
        assertThat(spec.getCategories()).containsExactlyInAnyOrder("museum", "shopping", "temple");
        assertThat(spec.getNames()).isEmpty();
    }

    @Test
    @DisplayName("合并 - 多源类别与点名取并集")
    void merge_unionsCategoriesAndNames() {
        AvoidSpec merged = AvoidSpec.fromRawInput("我不喜欢博物馆")
                .merge(AvoidSpec.of(List.of("temple")))
                .merge(AvoidSpec.fromPlaces(List.of(excludedPlace("寒山寺", "temple"))));
        assertThat(merged.getCategories()).contains("museum", "temple");
        assertThat(merged.getNames()).contains("寒山寺");
        assertThat(merged.promptLines()).anyMatch(l -> l.contains("博物馆"));
    }
}
