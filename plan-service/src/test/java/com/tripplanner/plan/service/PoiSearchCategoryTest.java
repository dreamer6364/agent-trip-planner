package com.tripplanner.plan.service;

import com.tripplanner.common.util.PlacePhraseRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 类别检索（v1.44.1）的守卫测试。
 *
 * <h3>背景：线上真出过的事故</h3>
 * 用户说「推荐几个特色美食」，旧的实现把「美食」喂给了 {@link PoiSearchService#searchByKeyword}
 * —— 那是给<b>专有地名</b>设计的模糊检索（单字切片 + 编辑距离重排）。原词路召回不足时
 * 它拿「美」去查全城，再用滑窗编辑距离把「美骆护肤造型」「美廉美超市」「味多美」全部放行
 * （{@code fuzzyScore("美骆","美食")=70}）。用户要吃的，卡片全是护肤店和超市。
 *
 * <p>类别检索的相关性来自高德大类本身（050000 里全是吃的），所以类别检索必须走
 * types 直查、<b>绝不能</b>复用地名模糊匹配。这里把两边都钉死。
 */
class PoiSearchCategoryTest {

    // ---------- 类别 → 高德大类映射 ----------

    @Test
    @DisplayName("TC-01 餐饮类词都映射到 050000（餐饮服务）")
    void diningMapsToFoodCategory() {
        for (String kw : List.of("美食", "餐厅", "咖啡馆", "小吃", "火锅", "夜市", "甜品", "奶茶", "茶馆", "酒吧")) {
            assertThat(PoiSearchService.categoryTypes(kw))
                    .as("类别词「%s」应有高德类型映射", kw)
                    .isEqualTo("050000");
        }
    }

    @Test
    @DisplayName("TC-02 景观/文化/购物词映射到对应大类")
    void otherCategoriesMap() {
        assertThat(PoiSearchService.categoryTypes("公园")).isEqualTo("110000");
        assertThat(PoiSearchService.categoryTypes("旅游景点")).isEqualTo("110000");
        assertThat(PoiSearchService.categoryTypes("博物馆")).isEqualTo("140000");
        assertThat(PoiSearchService.categoryTypes("购物中心")).isEqualTo("060000");
    }

    @Test
    @DisplayName("TC-03 PlacePhraseRules.searchKeyword 的每个可能输出都必须有类型映射 —— "
            + "漏一个，那个类别的推荐就会整级空掉")
    void everyPlacePhraseKeywordHasAmapTypes() throws Exception {
        // 反射读 PlacePhraseRules 的私有类别表，拿到全部「输出关键词」
        Field f = PlacePhraseRules.class.getDeclaredField("CATEGORY_KEYWORD");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> categoryKeyword = (Map<String, String>) f.get(null);

        assertThat(categoryKeyword).isNotEmpty();
        for (String output : categoryKeyword.values()) {
            // 用归一输出再过一遍 searchKeyword（它返回的就是输出本身）
            String kw = PlacePhraseRules.searchKeyword(output);
            assertThat(PoiSearchService.categoryTypes(kw))
                    .as("PlacePhraseRules 输出的类别词「%s」必须有高德类型映射，否则该类别推荐整级失效", kw)
                    .isNotNull();
        }
    }

    // ---------- 为什么绝不能走 fuzzyScore ----------

    @Test
    @DisplayName("TC-04 fuzzyScore 确实会把护肤店判成与「美食」相关 —— 这正是类别检索必须绕开它的证据")
    void fuzzyScoreWouldLetGarbageIn() {
        // 线上放行「美骆护肤造型」的机制：「美骆」与「美食」滑窗 lev=1 → 70 分
        assertThat(PoiSearchService.fuzzyScore("美骆护肤造型", "美食")).isGreaterThan(0);
        assertThat(PoiSearchService.fuzzyScore("美廉美超市", "美食")).isGreaterThan(0);
        // 也就是说：只要类别检索复用了 fuzzyScore，这类垃圾就一定进得来。
        // 守卫靠 verify-chat 契约的结构断言（PlaceRecommendService 第一级必须调 searchByCategory）。
    }

    // ---------- 入参边界 ----------

    @Test
    @DisplayName("TC-05 空关键词直接返回空，不碰任何下游")
    void blankKeywordReturnsEmpty() {
        PoiSearchService svc = new PoiSearchService(null, null, null);
        assertThat(svc.searchByCategory(null, "北京", 5)).isEmpty();
        assertThat(svc.searchByCategory("  ", "北京", 5)).isEmpty();
    }
}
