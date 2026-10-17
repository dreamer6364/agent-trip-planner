package com.tripplanner.trip.dto.request;

import lombok.Data;

/**
 * 从候选里挑一个具体地点（v1.42.0 功能 2A）。
 *
 * <p>用户说「加个咖啡馆」时给的是需求不是地名，落地侧硬闸门会拦住，
 * 由 plan-service 给出候选；用户点一张卡片就带着真实地名来落地。
 *
 * <p>lat/lng/durationMin 直接沿用候选上的值，省得落地侧再地理编码一次。
 */
@Data
public class PlaceChoiceRequest {

    /** 候选地点名（真实地名，如「颐和园」） */
    private String name;

    /** 候选坐标（可选，带上可省一次地理编码） */
    private Double lat;

    private Double lng;

    /** 期望停留时长（分钟，可选） */
    private Integer durationMin;
}
