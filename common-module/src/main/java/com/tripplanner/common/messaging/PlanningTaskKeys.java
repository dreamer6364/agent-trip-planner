package com.tripplanner.common.messaging;

import java.util.Map;

/**
 * 规划任务的「归属用户」在链路上的传递约定（Redis 键 + 消息字段名）。
 *
 * <p>ISSUE-030（1.38.30）：WebSocket 实时推送整条链路是断的，而且断在三处互不相关的地方，
 * 任意一处没修好，功能就仍然等于没上线：</p>
 * <ol>
 *   <li>会话从不注册 —— {@code registerSession} 全仓无调用点，在线表恒空；</li>
 *   <li>Redis 频道无人订阅 —— 监听器实现了 {@code MessageListener} 却没挂到任何容器上；</li>
 *   <li>进度消息没有 userId —— 发布体里根本没有这个字段，监听器 100% 走进 null 分支丢弃。</li>
 * </ol>
 *
 * <p>前两处是 notification-service 自己的事，第三处必须跨服务约定：
 * userId 由 trip-service 在<b>下发任务</b>时写进任务消息，planning-worker 收到后
 * 一边原样带进进度/事件消息，一边在 Redis 里留一份 {@code taskId → userId} 映射，
 * 供 notification-service 在"消息里没带"时兜底反查。键名与字段名两边必须一致，
 * 否则就是"这边按 A 键写、那边按 B 键读"的假修复，所以放在 common-module。</p>
 *
 * <h3>为什么要留映射而不只靠消息字段</h3>
 * <p>消息字段是"随消息走"的，一旦某个环节漏传就彻底找不回来，且<b>无人知晓</b> ——
 * 这正是本 issue 之前的表现：进度事件全被丢弃，日志里只有一行 warn。留一份映射后，
 * 即使上游漏传，消费端仍能按 taskId 反查到归属用户；查不到才是真·无法确定归属，
 * 那时才丢弃（并留下明确日志）。</p>
 */
public final class PlanningTaskKeys {

    /** Redis 频道：planning-worker 发布实时进度，notification-service 订阅后推给 WebSocket */
    public static final String PROGRESS_CHANNEL = "planning:progress:channel";

    /** {@code taskId → userId} 映射键前缀 */
    public static final String TASK_USER_PREFIX = "planning:task:";

    /** 映射键后缀 */
    private static final String TASK_USER_SUFFIX = ":userId";

    /** 消息里承载归属用户的字段名（进度消息与 Kafka 事件统一用这个名字） */
    public static final String USER_ID_FIELD = "userId";

    /**
     * 映射存活时间：与进度键 {@code planning:progress:{taskId}} 的 2 小时一致。
     * 任务结束后进度没人再看，映射同理；留更久只是占内存。
     */
    public static final long TASK_USER_TTL_HOURS = 2L;

    private PlanningTaskKeys() {
    }

    /** taskId → 映射键 */
    public static String taskUserKey(String taskId) {
        return TASK_USER_PREFIX + taskId + TASK_USER_SUFFIX;
    }

    /**
     * 从消息体里取 userId：容忍非 String（Jackson 反序列化成 Map 时数值型 ID 会变成 Number）。
     *
     * @param payload 消息体（进度消息 / Kafka 事件 / 任务消息）
     * @return userId；缺失或空白返回 null
     */
    public static String userIdOf(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        return asNonBlank(payload.get(USER_ID_FIELD));
    }

    private static String asNonBlank(Object raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.toString().trim();
        return value.isEmpty() ? null : value;
    }
}
