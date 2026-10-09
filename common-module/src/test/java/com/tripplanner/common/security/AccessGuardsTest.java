package com.tripplanner.common.security;

import com.tripplanner.common.exception.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ISSUE-009：资源可见性判定的统一口径
 *
 * <p>此前每个 Service 各写一遍属主校验，漏写即越权 —— 这里把它收敛成两个方法，
 * 所有资源读写入口调用同一份实现。</p>
 */
class AccessGuardsTest {

    private static final String OWNER = "u-owner";
    private static final String OTHER = "u-other";

    @Test
    @DisplayName("TC-01 属主读：放行")
    void requireReadable_owner_shouldPass() {
        assertThatCode(() -> AccessGuards.requireReadable("行程", "T1", OWNER, false, OWNER))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-02 他人读私有资源：拒绝")
    void requireReadable_otherPrivate_shouldBeForbidden() {
        assertThatThrownBy(() -> AccessGuards.requireReadable("行程", "T1", OWNER, false, OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-03 他人读公开资源：放行（只读）")
    void requireReadable_otherPublic_shouldPass() {
        assertThatCode(() -> AccessGuards.requireReadable("行程", "T1", OWNER, true, OTHER))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-04 匿名读：即便资源公开也拒绝")
    void requireReadable_anonymous_shouldBeForbidden() {
        assertThatThrownBy(() -> AccessGuards.requireReadable("行程", "T1", OWNER, true, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("登录");
        assertThatThrownBy(() -> AccessGuards.requireReadable("行程", "T1", OWNER, true, ""))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-05 属主写：放行")
    void requireOwnership_owner_shouldPass() {
        assertThatCode(() -> AccessGuards.requireOwnership("行程", "T1", OWNER, OWNER))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-06 他人写公开资源：仍然拒绝（公开只意味可读，不意味可写）")
    void requireOwnership_otherPublic_shouldBeForbidden() {
        assertThatThrownBy(() -> AccessGuards.requireOwnership("行程", "T1", OWNER, OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权修改");
    }

    @Test
    @DisplayName("TC-07 匿名写：拒绝")
    void requireOwnership_anonymous_shouldBeForbidden() {
        assertThatThrownBy(() -> AccessGuards.requireOwnership("行程", "T1", OWNER, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("登录");
    }

    @Test
    @DisplayName("TC-08 异常文案带资源类型，便于定位是哪个资源被拒")
    void message_shouldContainResourceType() {
        assertThatThrownBy(() -> AccessGuards.requireReadable("行程版本", "V1", OWNER, false, OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("行程版本");
    }
}
