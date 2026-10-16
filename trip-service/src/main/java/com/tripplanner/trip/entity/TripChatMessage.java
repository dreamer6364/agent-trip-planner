package com.tripplanner.trip.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 行程改稿对话记录（v1.41.0 功能 2）。
 *
 * <p>为什么必须落库：改稿是一轮轮累积的（"换成颐和园" → "第二天还是太赶" → "那删掉恭王府"），
 * 只放内存的话刷新页面就全没了 —— 用户既看不到自己说过什么，也无法追溯
 * "这一版行程究竟是为什么变成这样的"。assistant 消息还携带落地的结构化意图与结果，
 * 排障时可以直接看出"是解析错了还是落地错了"。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@TableName("trip_chat_messages")
public class TripChatMessage {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    @TableField("trip_id")
    private String tripId;

    @TableField("user_id")
    private String userId;

    /** user | assistant */
    @TableField("role")
    private String role;

    @TableField("content")
    private String content;

    /** assistant 消息：解析出的结构化意图（JSON） */
    @TableField("intent_json")
    private String intentJson;

    /** assistant 消息：是否真的落地生效 */
    @TableField("applied")
    private Boolean applied;

    /** assistant 消息：落地结果（新版本 id / 摘要，JSON） */
    @TableField("result_json")
    private String resultJson;

    /** 解析失败或落地失败的原因，直接展示给用户 */
    @TableField("error_msg")
    private String errorMsg;

    @TableField(value = "created_at", fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField("version")
    private Long version;
}
