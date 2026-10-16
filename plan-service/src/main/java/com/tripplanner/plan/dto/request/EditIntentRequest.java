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

    /** 第几轮对话（累计），便于提示词做多轮消歧 */
    private Integer round = 1;
}
