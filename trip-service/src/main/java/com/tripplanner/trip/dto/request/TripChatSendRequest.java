package com.tripplanner.trip.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 发送一句改稿指令（v1.41.0 功能 2）
 */
@Data
public class TripChatSendRequest {

    /** 用户这句话，例如「把故宫换成颐和园」 */
    @NotBlank(message = "改稿指令不能为空")
    private String message;
}
