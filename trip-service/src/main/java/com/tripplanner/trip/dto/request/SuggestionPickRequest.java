package com.tripplanner.trip.dto.request;

import lombok.Data;

/**
 * 挑一条诊断建议来执行（v1.43.0 功能 2B）。
 *
 * <p>用户说「太赶了」，系统算出负荷后给几条可执行建议（删哪个、谁缩到多少分钟），
 * 渲染成卡片；用户点一张卡片就带着建议 id 来落地。
 *
 * <p><b>只传 id，不传动作/目标名/时长</b>：命令完全以服务端算出的建议为准。
 * 让客户端把「删掉故宫」这种指令拼出来再传回去，等于开了一个伪造改稿指令的口子；
 * 而且建议是照着当时那个版本算的，客户端手里的字段可能早已过期。
 */
@Data
public class SuggestionPickRequest {

    /** 建议 id（诊断时生成，如 {@code sg-1}） */
    private String suggestionId;
}
