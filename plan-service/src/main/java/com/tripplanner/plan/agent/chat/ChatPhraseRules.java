package com.tripplanner.plan.agent.chat;

import java.util.regex.Pattern;

/**
 * 对话里的"寒暄"与"求推荐"识别（v1.44.0 功能 3）。
 *
 * <h3>为什么需要它</h3>
 * 改稿意图解析只认 replace/remove/add/retime/diagnose 五类动作，「你好」
 * 「给我推荐一个博物馆」这种话解析出来一定是 {@code action=null}。在对话助手眼里，
 * 这两种话一个要寒暄、一个要推荐 —— 处理方式完全不同：寒暄直接聊，
 * 求推荐得先去拿一批真实候选（否则又是把「博物馆」当假地名那一套）。
 *
 * <h3>判据取向：偏向"当成推荐"</h3>
 * 只有改稿解析失败的话才会流到这里，误判成推荐的代价只是回复下面多几张候选卡片，
 * 漏判的代价却是用户明明在求推荐、拿到的却是一句空话。所以这里的词表刻意收得宽。
 */
public final class ChatPhraseRules {

    private ChatPhraseRules() {
    }

    /** 用户在"要推荐"的明显信号词 */
    private static final Pattern RECOMMEND = Pattern.compile(
            "推荐|介绍|安利|好玩|哪[儿里]|去哪|逛逛|值得|怎么玩|咋玩|攻略|有什么|有啥|哪些|有没有|想去|想要|想找|想逛|有意思");

    /** 「有咖啡馆吗」「想找个地方么」这类带疑问尾的问句 */
    private static final Pattern ASK_FOR =
            Pattern.compile("(?:有|想要|想找|想逛)[^，。！？!?]{0,10}(?:吗|么|嘛)");

    /** 天气类问题（v1.54.0）：命中才去调高德 MCP，避免每轮闲聊都打外网 */
    private static final Pattern WEATHER = Pattern.compile(
            "天气|气温|温度|下雨|降雨|下雪|冷不冷|热不热|降温|升温|穿什么|风力|刮风");

    /** 句首寒暄/客套（只用于兜底文案的分支选择，不影响主链路） */
    private static final Pattern GREETING = Pattern.compile(
            "^(?:你好|您好|你好呀|嗨|哈喽|hello|hi|hey|在吗|在么|在不在|早上好|上午好|下午好|晚上好|早|晚安"
                    + "|谢谢|感谢|多谢|辛苦了|好的|好吧|行|可以|嗯|拜拜|再见)");

    /**
     * 这句话是不是在求推荐。
     *
     * @param text 用户原话（可为 null）
     */
    public static boolean isRecommendation(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String s = text.trim();
        return RECOMMEND.matcher(s).find() || ASK_FOR.matcher(s).find();
    }

    /**
     * 这句话是不是寒暄/客套。
     *
     * <p>只认句首：句中出现「谢谢」但整句是「把故宫换成颐和园谢谢」时不算寒暄
     * （那种话也走不到这里，但判据保持保守）。
     */
    public static boolean isGreeting(String text) {
        return text != null && GREETING.matcher(text.trim()).find();
    }

    /**
     * 这句话是不是在问天气（v1.54.0）。
     *
     * <p>只有命中才去调高德 MCP：天气查询要打外网，闲聊轮没必要多付一次网络往返。
     * 判据刻意收窄 —— 「今天怎么样」不算天气，「明天会下雨吗」算。
     */
    public static boolean isWeatherQuestion(String text) {
        return text != null && WEATHER.matcher(text.trim()).find();
    }
}
