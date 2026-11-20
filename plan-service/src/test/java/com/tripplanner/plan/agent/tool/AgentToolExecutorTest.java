package com.tripplanner.plan.agent.tool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 统一工具执行层硬约束：预算、去重、超时、只读与参数校验。
 */
class AgentToolExecutorTest {

    private AgentToolExecutor executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdown();
        }
    }

    private AgentTool tool(String name, boolean readOnly) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.spec()).thenReturn(new AgentToolSpec(
                name, name + " description", List.of("text"), List.of("text"),
                readOnly, ToolSource.BUILTIN, Set.of(ToolScope.REACT_PLAN), 3));
        when(tool.execute(any(), anyMap())).thenReturn(AgentToolResult.ok("ok"));
        return tool;
    }

    private AgentToolSession session(ToolPolicy policy, AgentTool... tools) {
        AgentToolRegistry registry = new AgentToolRegistry(List.of(tools), null);
        executor = new AgentToolExecutor(registry);
        return executor.start(ToolScope.REACT_PLAN, "run-1", "杭州", policy);
    }

    private static ToolPolicy policy(int maxTotal, int maxPerTool, int timeoutMs) {
        return new ToolPolicy(maxTotal, maxPerTool, 0, timeoutMs, 100, true, Set.of());
    }

    @Test
    @DisplayName("相同工具与参数第二次命中缓存，不再执行")
    void duplicateCall_shouldHitDedupeCache() {
        AgentTool tool = tool("echo", true);
        AgentToolSession session = session(policy(3, 3, 100), tool);

        AgentToolResult first = session.execute("echo", Map.of("text", "hi"));
        AgentToolResult second = session.execute("echo", Map.of("text", "hi"));

        assertThat(first.success()).isTrue();
        assertThat(second.success()).isTrue();
        verify(tool, times(1)).execute(any(), anyMap());
        assertThat(session.trace()).hasSize(2);
        assertThat(session.trace().get(1).deduplicated()).isTrue();
    }

    @Test
    @DisplayName("会话总预算用尽后拒绝新工具调用")
    void totalBudget_shouldRejectFurtherCalls() {
        AgentTool tool = tool("echo", true);
        AgentToolSession session = session(policy(1, 3, 100), tool);

        assertThat(session.execute("echo", Map.of("text", "a")).success()).isTrue();
        AgentToolResult blocked = session.execute("echo", Map.of("text", "b"));

        assertThat(blocked.success()).isFalse();
        assertThat(blocked.errorCode()).isEqualTo("TOOL_BUDGET");
        verify(tool, times(1)).execute(any(), anyMap());
    }

    @Test
    @DisplayName("同一工具调用次数超过单工具预算时拒绝")
    void perToolBudget_shouldRejectFurtherCalls() {
        AgentTool tool = tool("echo", true);
        AgentToolSession session = session(policy(3, 1, 100), tool);

        assertThat(session.execute("echo", Map.of("text", "a")).success()).isTrue();
        AgentToolResult blocked = session.execute("echo", Map.of("text", "b"));

        assertThat(blocked.success()).isFalse();
        assertThat(blocked.errorCode()).isEqualTo("TOOL_BUDGET");
    }

    @Test
    @DisplayName("工具执行超时返回 TOOL_TIMEOUT 并中止等待")
    void timeout_shouldReturnToolTimeout() {
        AgentTool slow = mock(AgentTool.class);
        when(slow.spec()).thenReturn(new AgentToolSpec(
                "slow", "slow", List.of("text"), List.of("text"),
                true, ToolSource.BUILTIN, Set.of(ToolScope.REACT_PLAN), 3));
        when(slow.execute(any(), anyMap())).thenAnswer(invocation -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            return AgentToolResult.ok("late");
        });
        AgentToolSession session = session(policy(3, 3, 50), slow);

        AgentToolResult result = session.execute("slow", Map.of("text", "a"));

        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("TOOL_TIMEOUT");
        assertThat(session.trace().get(0).errorCode()).isEqualTo("TOOL_TIMEOUT");
    }

    @Test
    @DisplayName("只读策略拦截写工具")
    void readOnlyPolicy_shouldBlockWriteTool() {
        AgentTool writeTool = tool("write", false);
        AgentToolSession session = session(policy(3, 3, 100), writeTool);

        AgentToolResult result = session.execute("write", Map.of("text", "a"));

        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("WRITE_BLOCKED");
        verify(writeTool, never()).execute(any(), anyMap());
    }

    @Test
    @DisplayName("必填参数缺失在执行前拦截")
    void missingRequiredArgument_shouldBeRejected() {
        AgentTool tool = tool("echo", true);
        AgentToolSession session = session(policy(3, 3, 100), tool);

        AgentToolResult result = session.execute("echo", Map.of());

        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("INVALID_ARGUMENT");
        verify(tool, never()).execute(any(), anyMap());
    }

    @Test
    @DisplayName("trace 参数摘要脱敏")
    void trace_shouldMaskSecretArguments() {
        AgentTool tool = tool("echo", true);
        AgentToolSession session = session(policy(3, 3, 100), tool);

        session.execute("echo", Map.of("text", "hi", "key", "super-secret"));

        assertThat(session.trace().get(0).arguments()).contains("***");
        assertThat(session.trace().get(0).arguments()).doesNotContain("super-secret");
    }
}
