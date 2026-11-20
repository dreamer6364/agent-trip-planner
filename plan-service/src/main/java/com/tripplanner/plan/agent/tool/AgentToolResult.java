package com.tripplanner.plan.agent.tool;

/**
 * 工具执行结果。
 *
 * @param success   是否成功
 * @param content   成功时为工具原始结果，失败时为可读错误
 * @param errorCode 失败错误码，成功时为 null
 */
public record AgentToolResult(boolean success, String content, String errorCode) {

    public static AgentToolResult ok(String content) {
        return new AgentToolResult(true, content == null ? "" : content, null);
    }

    public static AgentToolResult failure(String errorCode, String content) {
        return new AgentToolResult(false,
                content == null || content.isBlank() ? "工具执行失败" : content,
                errorCode == null || errorCode.isBlank() ? "TOOL_ERROR" : errorCode);
    }

    /**
     * 回填给 LLM 的 observation。
     */
    public String observation() {
        if (success) {
            return content;
        }
        return "错误：[" + errorCode + "] " + content;
    }
}
