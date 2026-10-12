package com.tripplanner.notification.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 进度消息 (WebSocket 推送)
 *
 * <p>ISSUE-030（1.38.30）：补上 {@code @NoArgsConstructor}。此前只有 {@code @Data @Builder}，
 * Lombok 只生成全参构造器、<b>不生成无参构造器</b>，Jackson 反序列化时直接抛
 * {@code InvalidDefinitionException: no Creators, like default constructor, exist} ——
 * 也就是说就算消息体里带上了 userId，{@code jsonUtils.fromJson(body, ProgressMessage.class)}
 * 也必然失败，被 catch 吞掉后什么都不推。这是推送链路上的第四处断点，
 * 不修的话前两处（会话注册、userId）修好了也依然一条都推不出去。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProgressMessage {

    // 消息类型: PROGRESS, COMPLETED, FAILED, REPLAN
    private String type;

    // 任务 ID
    private String taskId;

    // 行程 ID
    private String tripId;

    // 版本 ID
    private String versionId;

    /**
     * 归属用户（ISSUE-030）。
     *
     * <p>此前进度消息里根本没有这个字段，监听器只能去 {@code data} 子 Map 里找 userId，
     * 而发布方从未写过 —— 100% 命中 {@code null} 分支被丢弃。字段提到顶层，
     * 由 planning-worker 直接写入，推送链路才知道该推给谁。</p>
     */
    private String userId;

    // 进度 0-100
    private Integer percent;

    // 阶段: PARSE_INPUT, GEOCODE, BUILD_MODEL, SOLVE, ROUTE, PERSIST
    private String stage;

    // 描述信息
    private String message;

    // 结果版本 ID (完成时)
    private String resultVersionId;

    // 结果 URL (完成时)
    private String resultUrl;

    // 错误信息 (失败时)
    private String error;

    // 是否可重试 (失败时)
    private Boolean retryable;

    // 扩展数据
    private Map<String, Object> data;

    // 时间戳
    private LocalDateTime timestamp;
}