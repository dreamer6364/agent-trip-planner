package com.tripplanner.plan.agent.chat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对话规则识别守卫（v1.44.0 功能 3）。
 *
 * <h3>这里守什么</h3>
 * 「求推荐」判错方向的代价不对称：漏判 → 用户明明在求推荐却只拿到一句空话；
 * 误判 → 回复下面多几张候选卡片。所以判据偏向"当成推荐"，
 * 而<b>改稿类说法绝不判成推荐</b>（那些话根本流不到对话层，但判据要保持干净）。
 */
class ChatPhraseRulesTest {

    @Test
    @DisplayName("TC-01 求推荐的常见说法都认得出")
    void recognizesRecommendations() {
        assertTrue(ChatPhraseRules.isRecommendation("给我推荐一个博物馆"));
        assertTrue(ChatPhraseRules.isRecommendation("请你给我推荐几个博物馆"));
        assertTrue(ChatPhraseRules.isRecommendation("有什么好玩的"));
        assertTrue(ChatPhraseRules.isRecommendation("北京有哪些博物馆"));
        assertTrue(ChatPhraseRules.isRecommendation("附近有咖啡馆吗"));
        assertTrue(ChatPhraseRules.isRecommendation("我想去个安静点的地方"));
        assertTrue(ChatPhraseRules.isRecommendation("安利个夜市"));
        assertTrue(ChatPhraseRules.isRecommendation("三日游怎么玩"));
    }

    @Test
    @DisplayName("TC-02 寒暄/问行程不误判成求推荐（不相关卡片是纯打扰）")
    void doesNotTreatChatAsRecommendation() {
        assertFalse(ChatPhraseRules.isRecommendation("你好"));
        assertFalse(ChatPhraseRules.isRecommendation("故宫怎么样"));
        assertFalse(ChatPhraseRules.isRecommendation("这行程合理吗"));
        assertFalse(ChatPhraseRules.isRecommendation("第二天为什么这么满"));
        assertFalse(ChatPhraseRules.isRecommendation("三天够吗"));
        // 改稿说法也绝不能判成推荐（虽然它们走不到对话层）
        assertFalse(ChatPhraseRules.isRecommendation("把故宫换成颐和园"));
        assertFalse(ChatPhraseRules.isRecommendation("加个咖啡馆"));
        assertFalse(ChatPhraseRules.isRecommendation("去掉恭王府"));
    }

    @Test
    @DisplayName("TC-03 寒暄认句首：整句是别的话时不当寒暄")
    void recognizesGreetings() {
        assertTrue(ChatPhraseRules.isGreeting("你好"));
        assertTrue(ChatPhraseRules.isGreeting("  hi"));
        assertTrue(ChatPhraseRules.isGreeting("晚上好呀"));
        assertTrue(ChatPhraseRules.isGreeting("在吗"));
        assertTrue(ChatPhraseRules.isGreeting("谢谢"));
        assertFalse(ChatPhraseRules.isGreeting("推荐一个博物馆"));
        assertFalse(ChatPhraseRules.isGreeting("第二天太满了"));
    }

    @Test
    @DisplayName("TC-04 空值不炸")
    void handlesNull() {
        assertFalse(ChatPhraseRules.isRecommendation(null));
        assertFalse(ChatPhraseRules.isGreeting(null));
        assertFalse(ChatPhraseRules.isWeatherQuestion(null));
    }

    @Test
    @DisplayName("TC-05 天气问题才触发 MCP：问安排、寒暄都不算")
    void recognizesWeatherQuestions() {
        assertTrue(ChatPhraseRules.isWeatherQuestion("杭州明天天气怎么样"));
        assertTrue(ChatPhraseRules.isWeatherQuestion("明天下雨吗"));
        assertTrue(ChatPhraseRules.isWeatherQuestion("那边气温多少度"));
        assertTrue(ChatPhraseRules.isWeatherQuestion("要带外套吗，冷不冷"));
        assertFalse(ChatPhraseRules.isWeatherQuestion("今天怎么样"));
        assertFalse(ChatPhraseRules.isWeatherQuestion("第二天为什么这么满"));
        assertFalse(ChatPhraseRules.isWeatherQuestion("推荐一个博物馆"));
        assertFalse(ChatPhraseRules.isWeatherQuestion("你好"));
    }
}
