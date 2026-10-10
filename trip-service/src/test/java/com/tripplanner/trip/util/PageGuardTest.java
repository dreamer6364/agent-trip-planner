package com.tripplanner.trip.util;

import com.tripplanner.common.exception.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ISSUE-022（1.38.22）：分页参数的安全边界。
 *
 * <p>修复前 {@code size} 只有下界 {@code Math.max(1, size)}，
 * {@code offset = (page-1)*size} 是 int 运算 —— {@code size=2147483647&page=2}
 * 会溢出成负数并拼出 {@code LIMIT -?}，服务端直接 500；
 * {@code size=100000} 则把整表拉进内存（{@code /api/trips/public} 免登录可达）。
 */
class PageGuardTest {

    @Test
    @DisplayName("size 超过上限 - 收敛到 MAX_PAGE_SIZE 而不是照单全收")
    void size_overLimit_shouldBeClamped() {
        PageGuard.PageSpec spec = PageGuard.of(1, 100_000, "test");

        assertEquals(PageGuard.MAX_PAGE_SIZE, spec.size());
        assertEquals(0, spec.offset());
    }

    @Test
    @DisplayName("size 为 0 或负数 - 收敛到 1")
    void size_zeroOrNegative_shouldBeClampedToOne() {
        assertEquals(1, PageGuard.of(1, 0, "test").size());
        assertEquals(1, PageGuard.of(1, -5, "test").size());
    }

    @Test
    @DisplayName("page 为 0 或负数 - 收敛到 1")
    void page_zeroOrNegative_shouldBeClampedToOne() {
        assertEquals(1, PageGuard.of(0, 20, "test").page());
        assertEquals(0, PageGuard.of(-3, 20, "test").offset());
    }

    @Test
    @DisplayName("size 取 Integer.MAX_VALUE 且翻页 - offset 不得溢出为负数")
    void offset_maxIntSize_shouldNotOverflow() {
        PageGuard.PageSpec spec = PageGuard.of(2, Integer.MAX_VALUE, "test");

        // 修复前：(2-1) * 2147483647 在 int 里绕回 -2147483549 → LIMIT 负数 → SQL 语法错误
        assertTrue(spec.offset() > 0, "offset 必须为正，实际为 " + spec.offset());
        assertEquals(PageGuard.MAX_PAGE_SIZE, spec.offset(), "size 被钳到 100 后第 2 页偏移应为 100");
    }

    @Test
    @DisplayName("offset 超过上限 - 返回 400 而不是溢出或深拖垮数据库")
    void offset_beyondLimit_shouldThrowValidationError() {
        BizException ex = assertThrows(BizException.class,
                () -> PageGuard.of(2_000_000, 100, "listPublicTrips"));

        assertEquals(400, ex.getHttpStatus());
        assertEquals("VALIDATION_ERROR", ex.getCode());
        assertEquals(PageGuard.MAX_OFFSET, ex.getDetails().get("maxOffset"));
        assertEquals("listPublicTrips", ex.getDetails().get("scene"));
    }

    @Test
    @DisplayName("正常分页 - 参数原样透出")
    void normalPaging_shouldBePreserved() {
        PageGuard.PageSpec spec = PageGuard.of(3, 10, "listTrips");

        assertEquals(3, spec.page());
        assertEquals(10, spec.size());
        assertEquals(20, spec.offset());
    }

    @Test
    @DisplayName("offset 恰好在上限边界 - 仍然放行")
    void offset_atLimit_shouldBeAllowed() {
        int page = (int) (PageGuard.MAX_OFFSET / 100) + 1;

        assertEquals(1_000_000, PageGuard.of(page, 100, "test").offset());
    }
}
