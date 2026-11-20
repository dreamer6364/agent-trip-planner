package com.tripplanner.plan.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 解析「对话改稿」意图的请求（v1.41.0 功能 2）。
 *
 * <p>必须带上当前行程的活动清单：用户说"把故宫换成颐和园"时，"故宫"到底是第几天的、
 * 是不是行程里真的有，只有对着真实活动列表才判断得出来。不给清单就只能靠猜名字，
 * 命中率会掉一大截。
 */
@Data
public class EditIntentRequest {

    /** 用户这句话，例如「第二天下午太赶了，把故宫换成颐和园」 */
    @NotBlank(message = "改稿指令不能为空")
    private String rawInput;

    /** 目标城市，用于消歧（同名景点跨城很常见） */
    private String city;

    /**
     * 当前行程的活动清单，用于让模型对照真实名字定位。
     * 每项至少含 {@code poi_name}（或 {@code name}）与 {@code day}。
     */
    private List<Map<String, Object>> activities;

    /**
     * 最近几轮对话（时间正序，含 {@code role} / {@code content}）——指代消解要靠它（v1.45.0）。
     *
     * <p>用户第二轮说「把它删了」「这个不要了」时，光看这一句根本定位不到目标，
     * 必须有上一轮说过什么。这就是为什么这个字段不是可选优化：不带它，
     * 对话助手每一轮都得让用户把话说全。
     */
    private List<Map<String, Object>> history;

    /**
     * 本行程已成功落地的改稿记忆（时间正序，v1.55.0）。
     *
     * <p>让「把刚才那个改回来」有具体动作可指；只作为上下文，不是要重复执行的指令。
     */
    private List<String> memories;

    /** 第几轮对话（累计），便于提示词做多轮消歧 */
    private Integer round = 1;
}
