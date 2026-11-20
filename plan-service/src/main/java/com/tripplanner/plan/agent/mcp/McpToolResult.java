package com.tripplanner.plan.agent.mcp;

/**
 * tools/call 的结果。
 *
 * @param error 服务端声明的 isError
 * @param text  拼接后的文本内容（非 text 类型内容以占位符标注）
 */
public record McpToolResult(boolean error, String text) {
}
