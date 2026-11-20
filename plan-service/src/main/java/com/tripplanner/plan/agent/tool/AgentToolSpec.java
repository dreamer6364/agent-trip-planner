package com.tripplanner.plan.agent.tool;

import java.util.List;
import java.util.Set;

/**
 * 工具元数据：提示词目录、参数校验和执行策略共用同一份声明。
 *
 * @param name               工具名
 * @param description        工具说明
 * @param parameters         参数名列表
 * @param requiredParameters 必填参数名列表
 * @param readOnly           是否只读
 * @param source             工具来源
 * @param scopes             允许使用的场景
 * @param maxCallsPerRun     工具自身建议的单次运行最大调用次数
 */
public record AgentToolSpec(
        String name,
        String description,
        List<String> parameters,
        List<String> requiredParameters,
        boolean readOnly,
        ToolSource source,
        Set<ToolScope> scopes,
        int maxCallsPerRun) {

    public AgentToolSpec {
        parameters = parameters == null ? List.of() : List.copyOf(parameters);
        requiredParameters = requiredParameters == null ? List.of() : List.copyOf(requiredParameters);
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
    }

    public boolean supports(ToolScope scope) {
        return scopes.contains(scope);
    }
}
