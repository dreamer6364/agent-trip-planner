package com.tripplanner.trip.util;

import com.tripplanner.common.exception.BizException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 分页参数统一收口（ISSUE-022, 1.38.22）。
 *
 * <p>此前每个列表接口各自算 {@code Math.max(1, size)} 与 {@code (page-1)*size}：
 * <ul>
 *   <li><b>size 只有下界没有上界</b> —— {@code size=100000} 会把整表拉进内存，
 *       每条还要再走 N+1 的富化查询。{@code /api/trips/public} 是 permitAll，
 *       免登录即可触发，等同于一个公开的 OOM 按钮；</li>
 *   <li><b>offset 是 int 运算</b> —— {@code size=2147483647&page=2} 溢出成负数，
 *       拼出 {@code LIMIT -?, ?} 的非法 SQL，服务端 500。</li>
 * </ul>
 *
 * <p>现在三处列表（listTrips / listPublicTrips / getVersionHistory）共用同一套约束：
 * <ul>
 *   <li>size 钳到 {@code [1, 100]}（超限静默收敛到上限，不影响正常调用方）；</li>
 *   <li>page 钳到 {@code [1, …]}，offset 用 long 计算后校验上界，超限返回 400 而不是溢出/拖垮数据库。</li>
 * </ul>
 */
public final class PageGuard {

    /** 单页最大条数：超过这个值一律收敛到 100，防止整表加载 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 默认每页条数 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    /** 最大偏移量：再往后翻没有意义，且深分页会拖垮 MySQL（大 offset 需要扫描并丢弃大量行） */
    public static final long MAX_OFFSET = 1_000_000L;

    private PageGuard() {
    }

    /**
     * 归一化分页参数
     *
     * @param page  请求页码（从 1 起）
     * @param size  请求每页条数
     * @param scene 调用场景，仅用于错误信息定位（如 {@code listTrips}）
     * @return 可直接下传给 SQL 的安全分页参数
     * @throws BizException VALIDATION_ERROR(400) 当偏移量超过 {@link #MAX_OFFSET}
     */
    public static PageSpec of(int page, int size, String scene) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        // long 计算：int 乘法会在 (page-1)*size 溢出后绕回负数
        long offsetLong = (long) (safePage - 1) * safeSize;
        if (offsetLong > MAX_OFFSET) {
            throw BizException.validationError(
                    "分页偏移量超出上限，请缩小 page 或 size",
                    details(scene, safePage, safeSize, offsetLong));
        }
        return new PageSpec(safePage, safeSize, (int) offsetLong);
    }

    private static Map<String, Object> details(String scene, int page, int size, long offset) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("scene", scene == null ? "unknown" : scene);
        details.put("page", page);
        details.put("size", size);
        details.put("offset", offset);
        details.put("maxOffset", MAX_OFFSET);
        details.put("maxSize", MAX_PAGE_SIZE);
        return details;
    }

    /**
     * 归一化后的分页参数
     *
     * @param page   页码（≥1）
     * @param size   每页条数（∈[1,{@link #MAX_PAGE_SIZE}]）
     * @param offset SQL 偏移量（非负，且 ≤ {@link #MAX_OFFSET}）
     */
    public record PageSpec(int page, int size, int offset) {
    }
}
