package com.tripplanner.plan.dto.request;

import lombok.Data;

/**
 * 对话历史里的一轮（v1.44.0 功能 3）。
 */
@Data
public class ChatTurn {

    /** user | assistant */
    private String role;

    /** 这一轮的内容 */
    private String content;
}
