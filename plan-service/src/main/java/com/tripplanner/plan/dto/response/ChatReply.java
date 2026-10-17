package com.tripplanner.plan.dto.response;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 「对话助手」的回复（v1.44.0 功能 3）。
 *
 * <p>{@code candidates} 与功能 2A 的候选是同一批东西（name/type/address/rating/lat/lng），
 * 前端复用同一套卡片渲染与点选落地 —— 用户点一张卡，trip-service 就把它加进行程。
 */
@Data
public class ChatReply {

    /** 给用户看的一句话（或多句）回复 */
    private String reply;

    /** 推荐候选（非推荐轮为空列表），每项字段与 2A 一致 */
    private List<Map<String, Object>> candidates;

    /** 候选来源：amap | builtin，便于上游如实标注"这是离线兜底" */
    private String candidateSource;

    /** 补充说明（如"没太听出具体偏好"），没有时为 null */
    private String notice;

    /**
     * 这次回复是 LLM 不可用时的规则兜底。
     *
     * <p>如实标注而不是伪装成正常回复：兜底文案是写死的，用户看到一模一样的
     * 回复格式至少能判断"这会儿大脑没接上"。
     */
    private boolean fallback;
}
