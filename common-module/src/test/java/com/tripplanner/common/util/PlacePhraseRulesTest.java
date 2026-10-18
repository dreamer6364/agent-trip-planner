package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 泛指地点判定单元测试（v1.42.0 功能 2A）。
 *
 * <p>这个文件真正的价值在「不误杀」那一组：把「中山公园」「中国国家博物馆」
 * 判成泛指，会让用户明明说了具体地方却还要再选一次 —— 那是纯粹的打扰，
 * 而且是那种"功能上线后没人报、但人人都觉得难用"的问题。
 */
class PlacePhraseRulesTest {

    // ==================== isVague：必须拦下的泛指（真实缺陷场景） ====================

    @Test
    @DisplayName("泛指 - 纯类别词 - 应判为泛指")
    void isVague_bareCategory_shouldBeVague() {
        assertTrue(PlacePhraseRules.isVague("咖啡馆"), "加个咖啡馆 → 必须出候选，不能落库成「咖啡馆」");
        assertTrue(PlacePhraseRules.isVague("博物馆"));
        assertTrue(PlacePhraseRules.isVague("公园"));
        assertTrue(PlacePhraseRules.isVague("餐厅"));
    }

    @Test
    @DisplayName("泛指 - 带泛指标记 - 应判为泛指")
    void isVague_genericMarker_shouldBeVague() {
        assertTrue(PlacePhraseRules.isVague("别的博物馆"), "把故宫换成别的博物馆 → 不能落库成「别的博物馆」");
        assertTrue(PlacePhraseRules.isVague("其他的景点"));
        assertTrue(PlacePhraseRules.isVague("另一个咖啡馆"));
        assertTrue(PlacePhraseRules.isVague("类似的公园"));
        assertTrue(PlacePhraseRules.isVague("随便一个餐厅"));
    }

    @Test
    @DisplayName("泛指 - 带泛指后缀 - 应判为泛指")
    void isVague_vagueSuffix_shouldBeVague() {
        assertTrue(PlacePhraseRules.isVague("安静的地方"), "不能落库成「安静的地方」");
        assertTrue(PlacePhraseRules.isVague("有意思的去处"));
        assertTrue(PlacePhraseRules.isVague("好玩的场所"));
    }

    @Test
    @DisplayName("泛指 - 类别词加泛指限定词 - 应判为泛指")
    void isVague_categoryWithGenericPrefix_shouldBeVague() {
        assertTrue(PlacePhraseRules.isVague("附近的公园"));
        assertTrue(PlacePhraseRules.isVague("有名的餐厅"));
        assertTrue(PlacePhraseRules.isVague("一个咖啡馆"));
        assertTrue(PlacePhraseRules.isVague("当地特色小吃"));
    }

    @Test
    @DisplayName("泛指 - 纯描述短语（无类别词）- 应判为泛指")
    void isVague_pureDescription_shouldBeVague() {
        // 这类话里一个类别词都没有，却是最典型的"需求"而不是地名
        assertTrue(PlacePhraseRules.isVague("有特色的"), "不能落库成「有特色的」");
        assertTrue(PlacePhraseRules.isVague("有意思的"));
        assertTrue(PlacePhraseRules.isVague("风景好的"));
    }

    // ==================== isVague：绝不能误杀的真地名 ====================

    @Test
    @DisplayName("真地名 - 含类别词但不泛指 - 必须判为具体地名")
    void isVague_realPlaceName_shouldNotBeVague() {
        assertFalse(PlacePhraseRules.isVague("中山公园"), "中山公园是真地名，误判会打扰用户");
        assertFalse(PlacePhraseRules.isVague("中国国家博物馆"), "前缀是专名不是泛指限定词");
        assertFalse(PlacePhraseRules.isVague("首都博物馆"));
        assertFalse(PlacePhraseRules.isVague("颐和园"));
        assertFalse(PlacePhraseRules.isVague("故宫"));
        assertFalse(PlacePhraseRules.isVague("西湖风景区"));
        assertFalse(PlacePhraseRules.isVague("星巴克"));
        assertFalse(PlacePhraseRules.isVague("恭王府"));
    }

    @Test
    @DisplayName("边界 - null 与空白 - 不应判为泛指（交回上游处理）")
    void isVague_nullOrBlank_shouldNotBeVague() {
        assertFalse(PlacePhraseRules.isVague(null));
        assertFalse(PlacePhraseRules.isVague(""));
        assertFalse(PlacePhraseRules.isVague("   "));
    }

    // ==================== searchKeyword ====================

    @Test
    @DisplayName("搜索词 - 从用户原话提取类别关键词")
    void searchKeyword_shouldExtractCategoryKeyword() {
        assertEquals("咖啡馆", PlacePhraseRules.searchKeyword("加个咖啡馆"));
        assertEquals("咖啡馆", PlacePhraseRules.searchKeyword("第二天下午加个咖啡"));
        assertEquals("博物馆", PlacePhraseRules.searchKeyword("把故宫换成别的博物馆"));
        assertEquals("餐厅", PlacePhraseRules.searchKeyword("晚上加个餐厅"));
    }

    @Test
    @DisplayName("搜索词 - 最长匹配优先 - 否则「咖啡馆」会被「咖啡」抢先命中")
    void searchKeyword_shouldPreferLongestMatch() {
        // 「咖啡馆」比「咖啡」长，必须命中前者，两者送进 POI 搜索的关键词不同
        assertEquals("咖啡馆", PlacePhraseRules.searchKeyword("找个咖啡馆坐坐"));
        assertEquals("购物中心", PlacePhraseRules.searchKeyword("去购物中心逛逛"));
    }

    @Test
    @DisplayName("搜索词 - 无类别词 - 应返回 null 让调用方退化为通用推荐")
    void searchKeyword_noCategory_shouldReturnNull() {
        assertNull(PlacePhraseRules.searchKeyword("第二天加个安静的地方"));
        assertNull(PlacePhraseRules.searchKeyword("随便逛逛"));
        assertNull(PlacePhraseRules.searchKeyword(null));
        assertNull(PlacePhraseRules.searchKeyword(""));
    }

    @Test
    @DisplayName("一致性 - 判为泛指的名字必须能给出搜索词，或明确无搜索词")
    void vagueAndKeyword_shouldBeConsistent() {
        // 「咖啡馆」既判泛指、又能给出搜索词 → 可以出候选
        assertTrue(PlacePhraseRules.isVague("咖啡馆"));
        assertEquals("咖啡馆", PlacePhraseRules.searchKeyword("咖啡馆"));
        // 「安静的地方」判泛指但没有搜索词 → 调用方必须退化为该城通用推荐，
        // 而不是拿「安静的地方」去搜（那样搜出来的是噪声）
        assertTrue(PlacePhraseRules.isVague("安静的地方"));
        assertNull(PlacePhraseRules.searchKeyword("安静的地方"));
    }

    // ==================== v1.44.1：请求句式与菜系词 ====================

    @Test
    @DisplayName("请求句式 - 「推荐个老字号涮肉」是请求不是地名（线上被整句落过地）")
    void requestSentencesAreVague() {
        assertTrue(PlacePhraseRules.isVague("推荐个老字号涮肉"));
        assertTrue(PlacePhraseRules.isVague("推荐几个特色美食"));
        assertTrue(PlacePhraseRules.isVague("介绍几家烤鸭"));
        assertTrue(PlacePhraseRules.isVague("帮我找家面馆"));
        assertTrue(PlacePhraseRules.isVague("哪里有好吃的烧烤"));
        assertTrue(PlacePhraseRules.isVague("老字号涮肉"));
        assertTrue(PlacePhraseRules.isVague("正宗川菜"));
    }

    @Test
    @DisplayName("请求句式 - 搜索词要能从请求里提取出来，好去检索真实候选")
    void requestSentenceKeywordExtracted() {
        assertEquals("涮肉", PlacePhraseRules.searchKeyword("推荐个老字号涮肉"));
        assertEquals("美食", PlacePhraseRules.searchKeyword("推荐几个特色美食"));
        assertEquals("烤鸭", PlacePhraseRules.searchKeyword("介绍几家烤鸭"));
        assertEquals("面馆", PlacePhraseRules.searchKeyword("帮我找家面馆"));
        assertEquals("烧烤", PlacePhraseRules.searchKeyword("哪里有好吃的烧烤"));
    }

    @Test
    @DisplayName("不误杀 - 带菜系词的真店名不能被拦（宁可保守，不误杀真地名）")
    void realRestaurantNamesNotVague() {
        // 「全聚德烤鸭」以前缀「全聚德」结尾带类别词，但前缀不是泛指限定词
        assertFalse(PlacePhraseRules.isVague("全聚德烤鸭"));
        assertFalse(PlacePhraseRules.isVague("壹条龙涮肉"));
        assertFalse(PlacePhraseRules.isVague("海底捞火锅"));
        assertFalse(PlacePhraseRules.isVague("东来顺"));
    }
}
