package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 交通方式判据守卫（v1.46.0 ISSUE-061）。
 *
 * <p>守的是「把所有的行程的工具 都换成地铁」这类语音输入不再被当成
 * 「把「都」这个景点换掉」。判据表是解析层与落地层共用的单一真源，
 * 两边口径漂移（一边认「打车」一边不认）是最危险的失败方式。
 */
class TransportModeRulesTest {

    @Test
    @DisplayName("TC-01 截图原句：话题词要覆盖「行程的工具」（语音转写掉的「交通」二字）")
    void topicCoversXingchengGongju() {
        String text = "请你帮我把所有的行程的工具 都换成地铁";
        assertTrue(TransportModeRules.isTransportTopic(text), "「行程的工具」要算交通话题");
        assertEquals("地铁", TransportModeRules.mentioned(text));
        assertTrue(TransportModeRules.CHANGE_VERB.matcher(text).find(), "「换成」是动作词");
    }

    @Test
    @DisplayName("TC-02 常规说法：「把所有的交通都换成地铁」三件套齐全")
    void classicTransportSentence() {
        String text = "把所有的交通都换成地铁";
        assertTrue(TransportModeRules.isTransportTopic(text));
        assertEquals("地铁", TransportModeRules.mentioned(text));
    }

    @Test
    @DisplayName("TC-03 不是交通话题的句子不能误判：「去地铁站附近加个咖啡馆」")
    void metroStationIsNotTransportTopic() {
        String text = "去地铁站附近加个咖啡馆";
        assertFalse(TransportModeRules.isTransportTopic(text), "「地铁站附近」是地点不是交通话题");
    }

    @Test
    @DisplayName("TC-04 归一化表：四类规范模式 + 认不出返回 null")
    void normalizeTable() {
        assertEquals("transit", TransportModeRules.normalize("地铁"));
        assertEquals("transit", TransportModeRules.normalize("公共交通"));
        assertEquals("transit", TransportModeRules.normalize("公交"));
        assertEquals("drive", TransportModeRules.normalize("打车"));
        assertEquals("drive", TransportModeRules.normalize("驾车"));
        assertEquals("drive", TransportModeRules.normalize("出租车"));
        assertEquals("walk", TransportModeRules.normalize("步行"));
        assertEquals("walk", TransportModeRules.normalize("走路"));
        assertEquals("bike", TransportModeRules.normalize("骑行"));
        assertEquals("bike", TransportModeRules.normalize("自行车"));
        assertNull(TransportModeRules.normalize("飞船"), "认不出的方式必须返回 null，不能蒙一个");
        assertNull(TransportModeRules.normalize(null));
        assertNull(TransportModeRules.normalize("  "));
        assertNull(TransportModeRules.normalize("咖啡馆"), "地名不是交通方式");
    }

    @Test
    @DisplayName("TC-05 归一化要长词优先：「公共交通」不能被「公交」截胡（结果同为 transit，但口径要稳）")
    void longWordFirst() {
        assertEquals("transit", TransportModeRules.normalize("公共交通专用道"));
    }

    @Test
    @DisplayName("TC-06 标签回显：规范模式翻中文，原词认不出时原样返回，绝不输出 null")
    void labelOrName() {
        assertEquals("地铁/公交", TransportModeRules.labelOrName("地铁"));
        assertEquals("地铁/公交", TransportModeRules.labelOrName("subway"));
        assertEquals("驾车/打车", TransportModeRules.labelOrName("打车"));
        assertEquals("步行", TransportModeRules.labelOrName("步行"));
        assertEquals("魔法扫帚", TransportModeRules.labelOrName("魔法扫帚"), "认不出就原样回显");
        assertEquals("某个交通方式", TransportModeRules.labelOrName(null));
    }

    @Test
    @DisplayName("TC-07 闲聊不算改稿：没有动作词就不是 transport")
    void chatWithoutChangeVerb() {
        String text = "地铁方便吗";
        // 三件套缺动作词 —— parse 侧不会进 transport 分支（这里只验动作词缺席）
        assertFalse(TransportModeRules.CHANGE_VERB.matcher(text).find());
    }
}
