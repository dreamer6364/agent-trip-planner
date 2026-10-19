package com.tripplanner.trip.dto.request;

import lombok.Data;

/**
 * 一次行程改写指令（v1.41.0 功能 2）。
 *
 * <p>由 plan-service 解析出的 {@code EditIntent} 映射而来。刻意<b>不直接引用
 * plan-service 的 DTO</b>：两个服务之间只走 Feign + Map，把 DTO 也共享过去会让
 * "改一次字段要同时发两个服务"变成常态。
 *
 * <p>字段含义与 {@code EditIntent} 一一对应，去掉了解析侧的元信息
 * （confidence/fallback/notice），只留下落地真正需要的东西。
 */
@Data
public class ItineraryEditCommand {

    /** replace | remove | add | retime | transport | swap | move | shift | undo */
    private String action;

    /** 要改动的目标景点名（replace/remove/retime/swap/move/shift 用；add 无） */
    private String targetName;

    /** replace：换成什么；add：新增什么；swap：与谁交换 */
    private String newName;

    /** 目标天（1 基）；move 时是目的地天；为空则由落地侧按名字自行定位 */
    private Integer day;

    /** move：景点当前所在天（用于同名景点消歧） */
    private Integer sourceDay;

    /** shift：提前/推迟的分钟数（负数=提前，正数=推迟） */
    private Integer shiftMin;

    /** undo：要回到的版本号；为空则回到上一版 */
    private Integer versionNum;

    /** 目标时段：morning | afternoon | evening */
    private String timeOfDay;

    /** retime/add 的目标时长（分钟） */
    private Integer durationMin;

    /** 换入/新增点的坐标（可选，带上可省一次地理编码） */
    private Double lat;

    private Double lng;

    /**
     * add：已确认「仍要放入」（v1.48.0）。
     *
     * <p>默认 null/false 时，放不下就返回 {@code needFitDecision} 询问用户；
     * 用户在卡片上明确点了「仍要放入」之后才置 true —— 带着它跳过装不下的拦截，
     * 放进当天末尾并由上层如实告知会顺延到几点。
     */
    private Boolean force;
}
