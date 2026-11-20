package com.tripplanner.plan.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.agent.tool.AgentToolExecutor;
import com.tripplanner.plan.agent.tool.AgentToolRegistry;
import com.tripplanner.plan.agent.tool.AgentToolResult;
import com.tripplanner.plan.agent.tool.AgentToolSession;
import com.tripplanner.plan.agent.tool.ToolScope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

/**
 * ReAct Agent with tools.
 *
 * <p>工具选择、预算、超时、去重与 trace 统一交给 {@link AgentToolExecutor}；
 * 本类只负责推理循环与最终答案解析。
 */
@Slf4j
@Component
public class ReActAgent {

    private final AgentToolRegistry toolRegistry;
    private final AgentToolExecutor toolExecutor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${plan.react.max-iterations:5}")
    private int maxIterations = 5;

    private static final String SYSTEM_PROMPT = """
            You are a travel planning assistant. Analyze the user's trip description and produce a structured itinerary.

            You have access to the tools listed below.

            RULES:
            1. First, identify all places and meals from the user's description.
            2. Use geocode for places that need coordinates; use distance only when route feasibility matters.
            3. Use MCP tools for factual or real-time data (weather, POI, route) instead of guessing.
            4. Do NOT call tools for meal names (e.g. 海底捞, 全聚德) - they are restaurants, not waypoints.
            5. After gathering enough info, IMMEDIATELY output your final answer.
            6. Never invent a tool result. If a tool fails, continue with known information.

            Output format for tool calls:
            {"thought": "...", "action": {"tool": "<tool_name>", "params": {...}}}

            Output format for final answer (MUST include both places and meals):
            {"thought": "...", "finalAnswer": {"places": [{"name": "...", "type": "scenic|shopping|museum|park|temple|restaurant|other", "priority": "must|recommended|optional", "preferredDurationMin": 120, "lat": 0.0, "lng": 0.0}], "meals": [{"type": "breakfast|lunch|dinner", "durationMin": 90}]}}

            CRITICAL: On the LAST iteration, you MUST output a finalAnswer, even if you haven't gathered all info. Use best estimates for missing data.
            Output ONLY valid JSON. No markdown, no extra text.
            """;

    public ReActAgent(AgentToolRegistry toolRegistry, AgentToolExecutor toolExecutor) {
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
    }

    /**
     * Execute the ReAct loop with tool calls.
     */
    public Map<String, Object> executeReActLoop(
            dev.langchain4j.model.chat.ChatLanguageModel chatModel,
            String userRequest,
            String timeStart,
            String timeEnd,
            String transportMode,
            String city) {

        log.info("Starting ReAct loop for: {}", userRequest);
        int iterationLimit = Math.max(1, maxIterations);
        AgentToolSession tools = toolExecutor.start(
                ToolScope.REACT_PLAN, UUID.randomUUID().toString(), city);

        StringBuilder conversationHistory = new StringBuilder();
        conversationHistory.append(SYSTEM_PROMPT).append("\n\n");
        conversationHistory.append(toolRegistry.catalog(ToolScope.REACT_PLAN)).append("\n\n");
        conversationHistory.append("User: Plan a trip: ").append(userRequest)
                .append("\nTime: ").append(timeStart).append(" to ").append(timeEnd)
                .append("\nTransport: ").append(transportMode)
                .append("\nCity: ").append(city != null ? city : "auto-detect").append("\n");

        Map<String, Object> finalResult = new HashMap<>();
        Map<String, Object> toolResults = new HashMap<>();

        for (int i = 0; i < iterationLimit; i++) {
            log.info("ReAct iteration {}/{}", i + 1, iterationLimit);

            String prompt = conversationHistory.toString();
            if (i == iterationLimit - 1) {
                prompt += "\n\n[SYSTEM] This is the LAST iteration. You MUST output your finalAnswer now. "
                        + "Output a JSON with 'finalAnswer' containing all places and meals you've identified. "
                        + "Use best estimates for any missing coordinates.\n";
            }

            String llmResponse = callLlm(chatModel, prompt);
            log.debug("LLM response: {}", llmResponse);

            try {
                String cleaned = cleanJson(llmResponse);
                if (cleaned.isBlank()) {
                    log.warn("Empty LLM response at iteration {}", i + 1);
                    conversationHistory.append("Assistant: (empty)\n");
                    conversationHistory.append("[SYSTEM] Your response was empty. Please output valid JSON.\n");
                    continue;
                }

                JsonNode root = objectMapper.readTree(cleaned);
                if (root.has("finalAnswer")) {
                    JsonNode answer = root.get("finalAnswer");
                    List<Map<String, Object>> places = extractPlaces(answer);
                    List<Map<String, Object>> meals = extractMeals(answer);

                    if (places.isEmpty() && !toolResults.isEmpty()) {
                        places = buildPlacesFromToolResults(toolResults);
                    }
                    if (meals.isEmpty()) {
                        meals = inferMealsFromRequest(userRequest);
                    }

                    finalResult.put("places", places);
                    finalResult.put("meals", meals);
                    finalResult.put("toolResults", toolResults);
                    finalResult.put("toolTrace", tools.trace());
                    finalResult.put("toolSummary", tools.summary());
                    log.info("ReAct completed after {} iterations: places={}, meals={}, {}",
                            i + 1, places.size(), meals.size(), tools.summary());
                    return finalResult;
                }

                if (root.has("action")) {
                    JsonNode action = root.get("action");
                    String requestedTool = action.path("tool").asText("");
                    Map<String, Object> arguments = toArguments(action.get("params"));
                    ToolCall call = normalizeToolCall(requestedTool, arguments);
                    AgentToolResult result = tools.execute(call.tool(), call.arguments());
                    String observation = result.observation();
                    toolResults.put(call.tool() + "_" + i, observation);

                    conversationHistory.append("Assistant: ").append(cleaned).append("\n");
                    conversationHistory.append("User: Tool observation: ").append(observation).append("\n");
                } else {
                    log.warn("No action or finalAnswer in response at iteration {}", i + 1);
                    conversationHistory.append("Assistant: ").append(cleaned).append("\n");
                    conversationHistory.append("[SYSTEM] Please either call a tool with 'action' "
                            + "or provide your final answer with 'finalAnswer'.\n");
                }
            } catch (Exception e) {
                log.error("Failed to parse LLM response at iteration {}: {}", i + 1, e.getMessage());
                conversationHistory.append("Assistant: (parse error)\n");
                conversationHistory.append("[SYSTEM] Invalid JSON. Please output valid JSON with "
                        + "'action' or 'finalAnswer'.\n");
            }
        }

        log.warn("ReAct loop exhausted {} iterations, building fallback result; {}",
                iterationLimit, tools.summary());
        List<Map<String, Object>> places = buildPlacesFromToolResults(toolResults);
        List<Map<String, Object>> meals = inferMealsFromRequest(userRequest);
        finalResult.put("places", places);
        finalResult.put("meals", meals);
        finalResult.put("toolResults", toolResults);
        finalResult.put("toolTrace", tools.trace());
        finalResult.put("toolSummary", tools.summary());
        return finalResult;
    }

    private String callLlm(dev.langchain4j.model.chat.ChatLanguageModel chatModel, String prompt) {
        for (int retry = 0; retry < 3; retry++) {
            try {
                return chatModel.generate(prompt);
            } catch (Exception e) {
                boolean rateLimit = e.getMessage() != null && e.getMessage().contains("429");
                if (rateLimit && retry < 2) {
                    long waitMs = (retry + 1) * 5000L;
                    log.warn("LLM 速率限制，重试 {}/3，等待 {}ms", retry + 1, waitMs);
                    LockSupport.parkNanos(waitMs * 1_000_000L);
                    if (Thread.currentThread().isInterrupted()) {
                        throw e;
                    }
                } else {
                    throw e;
                }
            }
        }
        throw new IllegalStateException("LLM 调用失败");
    }

    private static String cleanJson(String response) {
        if (response == null) {
            return "";
        }
        return response.trim()
                .replaceAll("```json\\s*", "")
                .replaceAll("```\\s*", "")
                .trim();
    }

    private ToolCall normalizeToolCall(String toolName, Map<String, Object> params) {
        if (!"mcp".equals(toolName)) {
            return new ToolCall(toolName, params);
        }
        Object name = params.get("name");
        if (name == null || String.valueOf(name).isBlank()) {
            return new ToolCall("mcp", params);
        }
        Object arguments = params.get("arguments");
        Map<String, Object> args = new LinkedHashMap<>();
        if (arguments instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (key != null) {
                    args.put(String.valueOf(key), value);
                }
            });
        } else if (arguments instanceof String text && !text.isBlank()) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(text,
                        new TypeReference<Map<String, Object>>() { });
                args.putAll(parsed);
            } catch (Exception e) {
                log.debug("无法解析 mcp.arguments: {}", e.getMessage());
            }
        }
        return new ToolCall(String.valueOf(name), args);
    }

    private Map<String, Object> toArguments(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (node.isTextual()) {
            try {
                return objectMapper.readValue(node.asText(),
                        new TypeReference<Map<String, Object>>() { });
            } catch (Exception e) {
                return Map.of();
            }
        }
        if (!node.isObject()) {
            return Map.of();
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    /**
     * Build places from accumulated tool results when LLM fails to produce finalAnswer.
     */
    private List<Map<String, Object>> buildPlacesFromToolResults(Map<String, Object> toolResults) {
        List<Map<String, Object>> places = new ArrayList<>();
        for (Map.Entry<String, Object> entry : toolResults.entrySet()) {
            try {
                String json = String.valueOf(entry.getValue());
                if (json.contains("\"lat\"") && json.contains("\"lng\"")) {
                    JsonNode node = objectMapper.readTree(json);
                    if (node.has("success") && node.get("success").asBoolean() && node.has("lat")) {
                        Map<String, Object> place = new HashMap<>();
                        place.put("name", node.has("query") ? node.get("query").asText() : "unknown");
                        place.put("type", "scenic");
                        place.put("priority", "recommended");
                        place.put("preferredDurationMin", 120);
                        place.put("lat", node.get("lat").asDouble());
                        place.put("lng", node.get("lng").asDouble());
                        places.add(place);
                    }
                }
            } catch (Exception e) {
                log.debug("跳过无法解析的工具结果: {}", e.getMessage());
            }
        }
        return places;
    }

    /**
     * Infer meals from the raw user request.
     */
    private List<Map<String, Object>> inferMealsFromRequest(String userRequest) {
        List<Map<String, Object>> meals = new ArrayList<>();
        String lower = userRequest.toLowerCase();
        if (lower.contains("早餐") || lower.contains("breakfast")) {
            meals.add(Map.of("type", "breakfast", "durationMin", 60));
        }
        if (lower.contains("午餐") || lower.contains("中饭") || lower.contains("lunch")) {
            meals.add(Map.of("type", "lunch", "durationMin", 90));
        }
        if (lower.contains("晚餐") || lower.contains("晚饭") || lower.contains("dinner")
                || lower.contains("海底捞") || lower.contains("火锅") || lower.contains("吃一顿")
                || lower.contains("吃饭")) {
            meals.add(Map.of("type", "dinner", "durationMin", 90));
        }
        if (meals.isEmpty()) {
            meals.add(Map.of("type", "dinner", "durationMin", 90));
        }
        return meals;
    }

    private List<Map<String, Object>> extractPlaces(JsonNode answer) {
        List<Map<String, Object>> places = new ArrayList<>();
        if (answer.has("places")) {
            for (JsonNode p : answer.get("places")) {
                Map<String, Object> place = new HashMap<>();
                place.put("name", p.has("name") ? p.get("name").asText() : "");
                place.put("type", p.has("type") ? p.get("type").asText() : "scenic");
                place.put("priority", p.has("priority") ? p.get("priority").asText() : "recommended");
                place.put("preferredDurationMin",
                        p.has("preferredDurationMin") ? p.get("preferredDurationMin").asInt() : 120);
                if (p.has("lat")) {
                    place.put("lat", p.get("lat").asDouble());
                }
                if (p.has("lng")) {
                    place.put("lng", p.get("lng").asDouble());
                }
                places.add(place);
            }
        }
        return places;
    }

    private List<Map<String, Object>> extractMeals(JsonNode answer) {
        List<Map<String, Object>> meals = new ArrayList<>();
        if (answer.has("meals")) {
            for (JsonNode m : answer.get("meals")) {
                Map<String, Object> meal = new HashMap<>();
                meal.put("type", m.has("type") ? m.get("type").asText() : "lunch");
                meal.put("durationMin", m.has("durationMin") ? m.get("durationMin").asInt() : 90);
                meals.add(meal);
            }
        }
        return meals;
    }

    private record ToolCall(String tool, Map<String, Object> arguments) {
    }
}
