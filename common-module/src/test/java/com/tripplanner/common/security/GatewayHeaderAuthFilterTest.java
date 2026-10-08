package com.tripplanner.common.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GatewayHeaderAuthFilter} 单元测试（ISSUE-001）
 *
 * 覆盖：内部令牌缺失 / 不匹配 / 未配置时的 fail-closed 行为，以及正常链路
 *
 * @author TripForge Team
 * @since 1.38.1
 */
class GatewayHeaderAuthFilterTest {

    private static final String VALID_TOKEN = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String USER_ID = "user-001";

    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private MockFilterChain chain;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        request = new MockHttpServletRequest("GET", "/api/trips");
        response = new MockHttpServletResponse();
        chain = new MockFilterChain();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void applyIdentityHeaders() {
        request.addHeader("X-User-Id", USER_ID);
        request.addHeader("X-User-Email", "alice@example.com");
        request.addHeader("X-User-Name", "Alice");
        request.addHeader("X-User-Roles", "USER,ADMIN");
    }

    private Authentication run(String configuredToken, String providedToken) throws Exception {
        if (providedToken != null) {
            request.addHeader("X-Internal-Token", providedToken);
        }
        new GatewayHeaderAuthFilter(configuredToken).doFilter(request, response, chain);
        return SecurityContextHolder.getContext().getAuthentication();
    }

    @Test
    @DisplayName("过滤器 - 身份头齐全但缺少内部令牌 - 不设置认证")
    void doFilter_缺少内部令牌_不设置认证() throws Exception {
        applyIdentityHeaders();

        Authentication authentication = run(VALID_TOKEN, null);

        assertThat(authentication).isNull();
    }

    @Test
    @DisplayName("过滤器 - 内部令牌不匹配 - 不设置认证")
    void doFilter_内部令牌不匹配_不设置认证() throws Exception {
        applyIdentityHeaders();

        Authentication authentication = run(VALID_TOKEN, "wrong-token");

        assertThat(authentication).isNull();
    }

    @Test
    @DisplayName("过滤器 - 内部令牌不匹配 - 请求继续放行（匿名）")
    void doFilter_内部令牌不匹配_请求继续放行() throws Exception {
        applyIdentityHeaders();
        run(VALID_TOKEN, "wrong-token");

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("过滤器 - 未配置内部令牌 - 即使令牌头正确也不设置认证")
    void doFilter_未配置内部令牌_不设置认证() throws Exception {
        applyIdentityHeaders();

        Authentication authentication = run("", VALID_TOKEN);

        assertThat(authentication).isNull();
    }

    @Test
    @DisplayName("过滤器 - 内部令牌匹配 - 设置认证并携带角色")
    void doFilter_内部令牌匹配_设置认证并携带角色() throws Exception {
        applyIdentityHeaders();

        Authentication authentication = run(VALID_TOKEN, VALID_TOKEN);

        assertThat(authentication).isInstanceOf(JwtAuthenticationToken.class);
        JwtAuthenticationToken token = (JwtAuthenticationToken) authentication;
        assertThat(token.getUserId()).isEqualTo(USER_ID);
        assertThat(token.getEmail()).isEqualTo("alice@example.com");
        assertThat(token.getAuthorities())
                .extracting("authority")
                .containsExactlyInAnyOrder("ROLE_USER", "ROLE_ADMIN");
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("过滤器 - 内部令牌匹配但无身份头 - 不设置认证")
    void doFilter_内部令牌匹配但无身份头_不设置认证() throws Exception {
        Authentication authentication = run(VALID_TOKEN, VALID_TOKEN);

        assertThat(authentication).isNull();
    }
}
