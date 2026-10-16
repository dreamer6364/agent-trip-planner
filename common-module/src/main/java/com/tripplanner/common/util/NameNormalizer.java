package com.tripplanner.common.util;

import java.util.List;
import java.util.Locale;

/**
 * 地点名称归一化（v1.40.0）。
 *
 * <p>同一个景点在用户描述、LLM 候选、最终行程里会被写成各种样子：
 * "西湖" / "西湖风景区" / "西湖风景名胜区"。三处（澄清候选去重、行程落库前清洗、前端选择态）
 * 必须共用同一套"是不是同一个地方"的判断，否则会出现"同一处景点在弹窗里没去重、
 * 进了行程却因为字面不同又排了一次"的漂移。
 *
 * <p>只剥**不改变地点身份**的行政后缀（"西湖风景区"和"西湖"是同一个湖），
 * 不剥"公园/湿地/博物馆"这类有实义的词 —— 否则"中山公园"会被并进"中山"，
 * 一条真候选就这么被误杀。同理也不做包含关系匹配：
 * "博物馆"是"中国丝绸博物馆"的子串，但两者不是同一个地方。
 */
public final class NameNormalizer {

    private NameNormalizer() {
    }

    /** 剥掉后不改变地点身份的后缀；顺序由长到短，先匹配先剥 */
    public static final List<String> IDENTITY_NEUTRAL_SUFFIXES = List.of(
            "风景名胜区", "旅游度假区", "旅游风景区", "风景区", "旅游区", "名胜区", "景区");

    /**
     * @param name 原始地点名（可为 null）
     * @return 归一化后的小写 key；null / 空返回空串
     */
    public static String normalizeName(String name) {
        if (name == null) {
            return "";
        }
        String s = name.trim().replaceAll("[\\s\\u3000]+", "");
        for (String suffix : IDENTITY_NEUTRAL_SUFFIXES) {
            if (s.length() > suffix.length() + 1 && s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
                break;
            }
        }
        return s.toLowerCase(Locale.ROOT);
    }
}
