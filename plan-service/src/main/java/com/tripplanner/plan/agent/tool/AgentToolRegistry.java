package com.tripplanner.plan.agent.tool;

import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.mcp.McpTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内置工具与 MCP 工具的统一注册表。
 *
 * <p>工具目录直接由 {@link AgentToolSpec} 生成，避免提示词、参数校验和执行逻辑三处各写一套。
 */
@Slf4j
@Component
public class AgentToolRegistry {

    private final Map<String, AgentTool> builtIns;
    private final AmapMcpService mcpService;

    public AgentToolRegistry(List<AgentTool> tools, AmapMcpService mcpService) {
        Map<String, AgentTool> registered = new LinkedHashMap<>();
        if (tools != null) {
            for (AgentTool tool : tools) {
                if (tool == null || tool.spec() == null || tool.spec().name() == null
                        || tool.spec().name().isBlank()) {
                    continue;
                }
                registered.put(tool.spec().name(), tool);
            }
        }
        this.builtIns = Collections.unmodifiableMap(registered);
        this.mcpService = mcpService;
    }

    /**
     * 按场景查找工具；内置工具优先于同名 MCP 工具。
     */
    public Optional<AgentTool> find(ToolScope scope, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        AgentTool builtIn = builtIns.get(name);
        if (builtIn != null && builtIn.spec().supports(scope)) {
            return Optional.of(builtIn);
        }
        if (mcpService != null) {
            try {
                if (mcpService.isEnabled() && mcpService.hasTool(name)) {
                    McpTool spec = mcpService.tools().stream()
                            .filter(tool -> tool != null && name.equals(tool.name()))
                            .findFirst()
                            .orElse(new McpTool(name, "高德 MCP 工具 " + name, null));
                    return Optional.of(new McpAgentTool(mcpService, spec));
                }
            } catch (RuntimeException e) {
                log.debug("MCP 工具查找失败: name={}, error={}", name, e.toString());
            }
        }
        return Optional.empty();
    }

    /**
     * 当前场景可用的全部工具。
     */
    public List<AgentTool> available(ToolScope scope) {
        List<AgentTool> result = new ArrayList<>();
        for (AgentTool tool : builtIns.values()) {
            if (tool.spec().supports(scope)) {
                result.add(tool);
            }
        }
        if (mcpService != null && mcpService.isEnabled()) {
            try {
                for (McpTool tool : mcpService.tools()) {
                    if (tool != null && tool.name() != null && !tool.name().isBlank()
                            && !builtIns.containsKey(tool.name())) {
                        result.add(new McpAgentTool(mcpService, tool));
                    }
                }
            } catch (RuntimeException e) {
                log.warn("加载 MCP 工具目录失败，仅使用内置工具: {}", e.toString());
            }
        }
        return result;
    }

    /**
     * 当前场景可用工具名，用于未知工具的错误提示。
     */
    public List<String> availableNames(ToolScope scope) {
        return available(scope).stream().map(tool -> tool.spec().name()).toList();
    }

    /**
     * 生成给 LLM 的工具目录。
     */
    public String catalog(ToolScope scope) {
        List<AgentTool> available = available(scope);
        if (available.isEmpty()) {
            return "No tools are available for this scope.";
        }
        StringBuilder sb = new StringBuilder("Available tools:\n");
        appendGroup(sb, available, ToolSource.BUILTIN);
        if (available.stream().anyMatch(tool -> tool.spec().source() == ToolSource.MCP)) {
            sb.append("\nAmap MCP read-only tools (real-time map/weather/route data; ")
                    .append("at most 2 MCP calls per plan):\n");
            appendGroup(sb, available, ToolSource.MCP);
        }
        sb.append("\nCall exactly one tool per step with:\n")
                .append("{\"thought\":\"...\",\"action\":{\"tool\":\"<tool>\",\"params\":{...}}}\n")
                .append("Use MCP for factual or real-time data instead of guessing. ")
                .append("Do not call tools for meal names (they are restaurants, not waypoints).\n");
        return sb.toString();
    }

    private static void appendGroup(StringBuilder sb, List<AgentTool> tools, ToolSource source) {
        for (AgentTool tool : tools) {
            AgentToolSpec spec = tool.spec();
            if (spec.source() != source) {
                continue;
            }
            sb.append("- ").append(spec.name()).append(": ").append(oneLine(spec.description()));
            if (!spec.parameters().isEmpty()) {
                sb.append(" | params: ").append(String.join(", ", spec.parameters()));
            }
            if (!spec.requiredParameters().isEmpty()) {
                sb.append(" | required: ").append(String.join(", ", spec.requiredParameters()));
            }
            if (spec.readOnly()) {
                sb.append(" | read-only");
            }
            sb.append('\n');
        }
    }

    private static String oneLine(String value) {
        if (value == null) {
            return "";
        }
        String text = value.replaceAll("\\s+", " ").trim();
        return text.length() <= 180 ? text : text.substring(0, 180) + "…";
    }
}
