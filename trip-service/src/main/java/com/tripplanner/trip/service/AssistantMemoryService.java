package com.tripplanner.trip.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.entity.AssistantMemory;
import com.tripplanner.trip.repository.AssistantMemoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 行程助手动作记忆（v1.55.0）。
 *
 * <p>记忆只从「已经成功落地」的改稿结果生成，来源是
 * {@code AlternativeService.applyEditIntent} 返回的 {@code summary}。
 * 失败轮、纯诊断轮、普通闲聊都不记录 —— 否则用户问「你记得我改过什么」，
 * 助手会把「没改成」的尝试也当成事实说出来。
 *
 * <h3>为什么不在 plan-service 落库</h3>
 * 微服务职责边界：行程与对话数据归 trip-service；plan-service 只做解析/求解。
 * 记忆由 trip-service 写入，再把最近几条作为 {@code memories} 传给 plan-service
 * 拼进提示词，plan-service 不直接访问本表。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantMemoryService {

    /** 注入提示词的记忆条数：太多既费 token，也会让模型分不清当前指令与旧动作 */
    public static final int PROMPT_LIMIT = 8;
    /** 记忆面板一次最多展示的条数 */
    public static final int LIST_LIMIT = 50;

    private static final int MAX_CONTENT_LENGTH = 500;
    private static final String TYPE_ACTION = "ACTION";

    private final AssistantMemoryRepository memoryRepository;
    private final JsonUtils jsonUtils;

    /**
     * 记录一次成功的改稿动作。
     *
     * <p>本方法自己吞掉异常：记忆是锦上添花，绝不能因为记忆表写入失败
     * 把已经落地的行程改动或聊天回复回滚掉。
     *
     * @param userId          用户 ID
     * @param tripId          行程 ID
     * @param sourceMessageId 来源助手消息 ID（唯一索引防重复）
     * @param intent          改稿意图
     * @param applied         落地结果，成功时含 {@code summary}
     */
    public void recordAction(String userId, String tripId, String sourceMessageId,
                             Map<String, Object> intent, Map<String, Object> applied) {
        if (userId == null || tripId == null || sourceMessageId == null || sourceMessageId.isBlank()) {
            return;
        }
        if (applied == null || !Boolean.TRUE.equals(applied.get("success"))) {
            return;
        }
        if (Boolean.TRUE.equals(applied.get("diagnosed"))
                || Boolean.TRUE.equals(applied.get("needChoice"))
                || Boolean.TRUE.equals(applied.get("needFitDecision"))) {
            return;
        }
        String content = summaryOf(intent, applied);
        if (content == null || content.isBlank()) {
            return;
        }

        AssistantMemory memory = new AssistantMemory();
        memory.setUserId(userId);
        memory.setTripId(tripId);
        memory.setMemoryType(TYPE_ACTION);
        memory.setContent(truncate(content));
        memory.setIntentJson(toJson(intent));
        memory.setResultJson(toJson(applied));
        memory.setSourceMessageId(sourceMessageId);
        try {
            memoryRepository.insert(memory);
        } catch (DuplicateKeyException e) {
            // 同一条助手消息只记一次：重复调用（重试/补偿）直接忽略
            log.debug("动作记忆已存在，跳过: sourceMessageId={}", sourceMessageId);
        } catch (Exception e) {
            log.warn("写入动作记忆失败，不影响本轮对话: tripId={}, err={}", tripId, e.toString());
        }
    }

    /** 最近若干条记忆摘要（时间正序，供提示词使用） */
    public List<String> promptLines(String userId, String tripId) {
        List<AssistantMemory> list = memoryRepository.findRecentByTrip(userId, tripId, PROMPT_LIMIT);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        // 先按「新→旧」去重（保留最近一次），再反转为「旧→新」给提示词；
        // 反过来先去重会让同内容的旧记录抢在最新记录前面，时间线就错了。
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (AssistantMemory memory : list) {
            if (memory.getContent() != null && !memory.getContent().isBlank()) {
                unique.add(memory.getContent().trim());
            }
        }
        List<String> chronological = new ArrayList<>(unique);
        Collections.reverse(chronological);
        return List.copyOf(chronological);
    }

    /** 记忆面板列表（新→旧） */
    public List<AssistantMemory> list(String userId, String tripId) {
        List<AssistantMemory> list = memoryRepository.findRecentByTrip(userId, tripId, LIST_LIMIT);
        return list == null ? List.of() : list;
    }

    /** 清除一段行程下的记忆（软删除），返回清除条数 */
    public int clear(String userId, String tripId) {
        return memoryRepository.softDeleteByTrip(userId, tripId);
    }

    private String summaryOf(Map<String, Object> intent, Map<String, Object> applied) {
        String content = text(applied.get("summary"));
        if (content == null) {
            content = text(intent == null ? null : intent.get("summary"));
        }
        if (content == null) {
            content = text(applied.get("message"));
        }
        return content == null ? null : content.replaceAll("\\s+", " ").trim();
    }

    private String toJson(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return jsonUtils.toJson(value);
        } catch (Exception e) {
            log.debug("记忆详情序列化失败，忽略: err={}", e.toString());
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String truncate(String content) {
        if (content.length() <= MAX_CONTENT_LENGTH) {
            return content;
        }
        return content.substring(0, MAX_CONTENT_LENGTH - 1) + "…";
    }
}
