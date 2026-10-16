package com.tripplanner.plan.dto.response;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 候选景点。
 *
 * <p>{@code reason} 是这个功能的关键：只给名字等于让用户盲选，
 * 必须说明"为什么是它"，用户才有依据判断要不要。
 *
 * <p>坐标/评分/地址由高德 POI 回填（{@code poiMatched=true}）。LLM 给的名字
 * 未必真实存在，回填不上时前端不应把它当成可导航的地点展示。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClarifyCandidate {

    private String id;

    /** 景点名 */
    private String name;

    /** 类别：scenic / museum / park / temple / food / shopping ... */
    private String category;

    /** 推荐理由（一句话，说清与用户模糊描述的对应关系） */
    private String reason;

    /** 标签，如 安静 / 适合老人 / 夜景 / 免费 */
    private List<String> tags = new ArrayList<>();

    /** 建议停留时长（分钟） */
    private Integer durationMin;

    private Double rating;

    private String address;

    private Double lat;

    private Double lng;

    /** 是否成功用高德 POI 回填了坐标/地址 —— 前端据此决定是否展示"在地图上看" */
    private boolean poiMatched;

    /** 候选来源：llm（大模型给出）/ poi（POI 搜索补全）/ fallback（降级库） */
    private String source;
}
