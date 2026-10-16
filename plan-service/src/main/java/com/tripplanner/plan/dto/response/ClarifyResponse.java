package com.tripplanner.plan.dto.response;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模糊需求澄清结果。
 *
 * <p>约定：{@code success=false} 表示连降级都没能给出任何候选，此时前端应退回
 * 普通输入而不是展示一个空面板。{@code fallback=true} 表示走了本地降级
 * （LLM 不可用/超时/没配 key），功能仍可用，只是候选质量下降 —— 前端据此提示用户。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClarifyResponse {

    private boolean success;

    /** 回显轮次，便于前端把结果与请求对上（网络乱序时很重要） */
    private Integer round;

    /** 解析出的城市（可能是从 rawInput 推断出来的） */
    private String city;

    /** 一句话总结：我理解你想要的是…… */
    private String summary;

    /** 已识别的需求槽位（主题/预算/同行人/节奏…），便于前端展示"AI 已读到" */
    private Map<String, Object> slots = new LinkedHashMap<>();

    /** 仍缺失、值得再问的信息 */
    private List<String> missingSlots = new ArrayList<>();

    private List<ClarifyCandidate> candidates = new ArrayList<>();

    private List<ClarifyQuestion> questions = new ArrayList<>();

    /** 是否走了本地降级路径 */
    private boolean fallback;

    /** 降级/失败原因（正常路径为 null） */
    private String notice;
}
