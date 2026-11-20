package com.tripplanner.plan.agent.mcp;

/**
 * MCP 协议/传输层异常。
 *
 * <p>消息中不得出现带 key 的完整 URL —— 高德的 key 是放在 query 里的。
 */
public class McpException extends RuntimeException {

    private final int httpStatus;

    public McpException(String message) {
        this(message, -1);
    }

    public McpException(String message, int httpStatus) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** Streamable HTTP 规范：404 表示会话已失效，需要重新 initialize。 */
    public boolean sessionLost() {
        return httpStatus == 404;
    }
}
