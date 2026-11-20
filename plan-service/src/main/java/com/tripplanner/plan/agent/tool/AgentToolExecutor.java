package com.tripplanner.plan.agent.tool;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具执行器：为每次 Agent 运行创建独立会话，集中执行预算、超时、去重与 trace。
 */
@Component
public class AgentToolExecutor {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    private final AgentToolRegistry registry;
    private final ExecutorService pool = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, "agent-tool-" + THREAD_SEQ.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });

    public AgentToolExecutor(AgentToolRegistry registry) {
        this.registry = registry;
    }

    public AgentToolSession start(ToolScope scope, String runId, String city) {
        return start(scope, runId, city, ToolPolicy.forScope(scope));
    }

    public AgentToolSession start(ToolScope scope, String runId, String city, ToolPolicy policy) {
        return new AgentToolSession(registry, scope, runId, city,
                policy == null ? ToolPolicy.forScope(scope) : policy, pool);
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
