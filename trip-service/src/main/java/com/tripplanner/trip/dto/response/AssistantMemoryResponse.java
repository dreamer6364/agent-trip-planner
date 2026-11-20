package com.tripplanner.trip.dto.response;

import com.tripplanner.trip.entity.AssistantMemory;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 行程助手记忆条目（v1.55.0）。
 *
 * <p>不把 {@code intentJson}/{@code resultJson} 直接暴露给前端：
 * 面板只需要展示一句话摘要，结构化细节留在库里排障用。
 */
@Data
public class AssistantMemoryResponse {

    private String id;
    private String memoryType;
    private String content;
    private String sourceMessageId;
    private LocalDateTime createdAt;

    public static AssistantMemoryResponse from(AssistantMemory memory) {
        AssistantMemoryResponse response = new AssistantMemoryResponse();
        response.setId(memory.getId());
        response.setMemoryType(memory.getMemoryType());
        response.setContent(memory.getContent());
        response.setSourceMessageId(memory.getSourceMessageId());
        response.setCreatedAt(memory.getCreatedAt());
        return response;
    }
}
