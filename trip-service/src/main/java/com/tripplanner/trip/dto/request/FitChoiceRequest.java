package com.tripplanner.trip.dto.request;

import lombok.Data;

/**
 * 对"当天放不下"的询问做出选择（v1.48.0）。
 *
 * <p>加景点时如果当天既没有整段空档、末尾也接不上，落地侧不会硬塞，
 * 而是返回 {@code needFitDecision} + 可替换候选。用户在这里二选一：
 * <ul>
 *   <li>{@code replace}：替换掉某个已有安排（必须带 {@code targetName}，
 *       且必须是服务端当时给出的候选之一）</li>
 *   <li>{@code insert}：仍要放入（排到当天末尾、后续顺延，回复会如实告知排到几点）</li>
 * </ul>
 *
 * <p>刻意<b>只收选择本身</b>：地点名、时长、坐标都从消息里存的那份 {@code dayFit} 取，
 * 客户端传不了任意指令。
 */
@Data
public class FitChoiceRequest {

    /** replace | insert */
    private String choice;

    /** 替换目标名（choice=replace 时必填；必须是候选之一） */
    private String targetName;
}
