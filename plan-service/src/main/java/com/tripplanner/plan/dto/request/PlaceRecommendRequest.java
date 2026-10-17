package com.tripplanner.plan.dto.request;

import lombok.Data;

import java.util.List;

/**
 * 地点推荐请求（v1.42.0 功能 2A）。
 *
 * <p>用户说「加个咖啡馆」「换个别的博物馆」时，说的是类别不是地名，
 * 不能直接落库 —— 要先拿这个请求换一批真实候选，让用户挑一个。
 */
@Data
public class PlaceRecommendRequest {

    /** 目标城市 */
    private String city;

    /** 用户原话（"加个咖啡馆"）或已经抽出来的类别词（"咖啡馆"） */
    private String query;

    /** 需要排除的名字：大多是行程里已经排过的，避免推荐一个重复的地方 */
    private List<String> exclude;

    /** 想要的候选条数（1-10，缺省 5） */
    private Integer limit;
}
