package com.tripplanner.worker.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 活动 ID 生成器
 *
 * <p>ISSUE-016：修复前所有活动 ID 都是 {@code UUID.randomUUID()}，同一条 Kafka 消息被重投
 * （{@code AckMode.MANUAL_IMMEDIATE} + 崩溃/重平衡）时，两次规划产出内容相同、
 * 但 ID 全异的行程版本 —— 既无法用 ID 识别重复，也让版本 diff / 增量重规划的对位关系
 * 全部失效。</p>
 *
 * <p>改为内容寻址：{@code (tripId, day, startMin, name)} 相同 → ID 相同。
 * 带 tripId 是为了避免不同行程的活动撞 ID。</p>
 */
public final class ActivityIds {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ActivityIds() {
    }

    /**
     * 确定性活动 ID（32 位十六进制，与原 UUID 去横线后同长度）
     *
     * @param tripId   行程 ID（可空，空串按空处理）
     * @param day      第几天（1 基）
     * @param startMin 相对行程起点的开始分钟数
     * @param name     活动名称
     */
    public static String deterministic(String tripId, int day, int startMin, String name) {
        String seed = (tripId == null ? "" : tripId)
                + '|' + day
                + '|' + startMin
                + '|' + (name == null ? "" : name);
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制实现的算法，到不了这里
            throw new IllegalStateException("SHA-256 not available", e);
        }
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            sb.append(HEX[(digest[i] >> 4) & 0x0f]).append(HEX[digest[i] & 0x0f]);
        }
        return sb.toString();
    }
}
