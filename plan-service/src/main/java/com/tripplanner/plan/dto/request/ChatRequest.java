package com.tripplanner.plan.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 「对话助手」的请求（v1.44.0 功能 3）。
 *
 * <p>与 {@link EditIntentRequest} 的分工：那个只回答"这句话是不是改稿指令、
 * 是什么意思"；这里回答"用户就是在聊天/提问/求推荐"，需要的是<b>一句人话回复</b>。
 * 两者都由 trip-service 在收到消息后调用：先解析改稿意图，解析不出来才来这里。
 *
 * <p>必须带上行程与最近对话：脱离上下文，"推荐一个博物馆"不知道推荐哪个城的、
 * "第一天怎么样"不知道第一天是什么。上下文越全，回复越像"这个行程的助手"。
 */
@Data
public class ChatRequest {

    /** 用户这句话，例如「你好」「给我推荐一个博物馆」「故宫怎么样」 */
    @NotBlank(message = "消息不能为空")
    private String message;

    /** 目标城市（行程里识别出来的），用于推荐与回答 */
    private String city;

    /**
     * 当前行程的活动清单，每项至少含 {@code poi_name}（或 {@code name}）与 {@code day}。
     */
    private List<Map<String, Object>> activities;

    /**
     * 最近几轮对话（时间正序），每项 {@code {role: user|assistant, content: "..."}}。
     *
     * <p>没有历史时 LLM 只能看到孤立一句，"改成 3 天"这种指代就接不上。
     */
    private List<ChatTurn> history;

    /**
     * 本行程已成功落地的改稿记忆（时间正序，v1.55.0）。
     *
     * <p>与 history 的区别：history 是"说过什么"，memories 是"行程真的改成了什么"。
     * 只用于回答"你记得我改过什么"或理解"把刚才那个改回来"，不是新指令。
     */
    private List<String> memories;
}
