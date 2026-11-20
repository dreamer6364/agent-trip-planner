package com.tripplanner.trip.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 行程助手动作记忆（v1.55.0）。
 *
 * <p>只记录 {@code AlternativeService.applyEditIntent} 成功落地的改稿结论，
 * 不记录失败轮、纯诊断轮或普通闲聊。{@code content} 是给用户看、也直接注入
 * 提示词的一句话摘要；{@code intentJson}/{@code resultJson} 保留结构化细节，
 * 便于排障与后续扩展。
 */
@Data
@TableName("assistant_memories")
public class AssistantMemory {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    @TableField("user_id")
    private String userId;

    @TableField("trip_id")
    private String tripId;

    /** ACTION：一次已落地的改稿动作；PREFERENCE：用户偏好（预留） */
    @TableField("memory_type")
    private String memoryType;

    @TableField("content")
    private String content;

    @TableField("intent_json")
    private String intentJson;

    @TableField("result_json")
    private String resultJson;

    /** 来源助手消息；唯一索引兜底防重复写入 */
    @TableField("source_message_id")
    private String sourceMessageId;

    @TableField(value = "created_at", fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(value = "updated_at", fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    /** 软删除时间；非空表示用户已清除 */
    @TableField("deleted_at")
    private LocalDateTime deletedAt;
}
