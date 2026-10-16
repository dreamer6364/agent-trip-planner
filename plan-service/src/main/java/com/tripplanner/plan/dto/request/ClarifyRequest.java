package com.tripplanner.plan.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 模糊需求澄清请求（v1.39.0）。
 *
 * <p>用户在创建行程时往往只给一句模糊描述（"想找个安静点的古镇""带老人走得慢些"），
 * 直接交给规划器会得到一个"猜"的行程。本接口把"猜"这一步摊开给用户：
 * 先给出若干候选景点 + 若干澄清问题，用户勾选/作答后再规划。
 *
 * <p>多轮能力由 {@code round} + {@code selected} + {@code answers} + {@code exclude} 共同构成：
 * 每一轮都把上一轮的结果带回来，因此"补充一句话"不需要重新描述整个需求。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClarifyRequest {

    /** 用户的模糊描述（必填） */
    @NotBlank(message = "需求描述不能为空")
    @Size(max = 1000, message = "需求描述最多1000字")
    private String rawInput;

    /** 目的地城市（可空，缺省由 LLM 从 rawInput 推断） */
    private String city;

    private String timeStart;

    private String timeEnd;

    /** 交通方式：mixed / walk / transit / drive / bike */
    private String transportMode;

    /** 节奏：compact / moderate / relaxed */
    private String pace;

    /**
     * 第几轮澄清（1 起）。大于 1 时提示词会把已选/已答一并带进去，
     * 让 LLM 基于新信息收窄候选，而不是重新给一批。
     */
    private Integer round = 1;

    /** 用户已选中的候选景点名（会写回最终需求描述） */
    private List<String> selected = new ArrayList<>();

    /** 用户已作答的澄清问题 */
    private List<ClarifyAnswer> answers = new ArrayList<>();

    /**
     * 需要排除的候选景点名 —— "换一批"时前端把当前这一批的名字全部带回来，
     * 否则 LLM 大概率会把同样的名字再给一遍（换了个寂寞）。
     */
    private List<String> exclude = new ArrayList<>();

    /** 候选数量上限（缺省 6，最大 10） */
    private Integer limit = 6;
}
