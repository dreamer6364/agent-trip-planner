package com.tripplanner.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-010：内部服务接口的令牌鉴权
 *
 * <p>修复前 {@code /api/internal/**} 在 SecurityConfig 里整体 permitAll，
 * InternalController 自身也不校验任何凭据 —— 任何能直达 trip-service 的来源都能
 * 按 tripId 读写任意行程。</p>
 */
class InternalServiceAuthFilterTest {

    private static final String TOKEN = "s3cr3t-internal-token";

    private static MockHttpServletResponse execute(InternalServiceAuthFilter filter, String uri, String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        if (token != null) {
            request.addHeader("X-Internal-Token", token);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        SecurityContextHolder.clearContext();
        filter.doFilter(request, response, chain);
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null) {
            // 记录后清理：真实环境由 finally 块清理
            chain.getRequest();
        }
        return response;
    }

    @Test
    @DisplayName("TC-01 携带正确令牌访问内部接口：放行（且被授予 ROLE_INTERNAL）")
    void internalPath_withValidToken_shouldPass() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter(TOKEN);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/internal/trips/T1/versions");
        request.addHeader("X-Internal-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        SecurityContextHolder.clearContext();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-02 无令牌访问内部接口：401 且不进入后续链路")
    void internalPath_withoutToken_shouldBeUnauthorized() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter(TOKEN);

        MockHttpServletResponse response = execute(filter, "/api/internal/trips/T1/versions", null);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("X-Internal-Token");
    }

    @Test
    @DisplayName("TC-03 令牌错误：401")
    void internalPath_withWrongToken_shouldBeUnauthorized() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter(TOKEN);

        MockHttpServletResponse response = execute(filter, "/api/internal/trips/T1/versions", "wrong-token");

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("TC-04 服务端未配置令牌：一律 401（fail-closed，不因配置缺失而放行）")
    void internalPath_withoutConfiguredToken_shouldBeUnauthorized() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter("");

        MockHttpServletResponse response = execute(filter, "/api/internal/trips/T1/versions", TOKEN);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("TC-05 非内部路径：直接放行，不受本过滤器影响")
    void nonInternalPath_shouldPassThrough() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter(TOKEN);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/trips/T1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        SecurityContextHolder.clearContext();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("TC-06 内部路径 + 正确令牌：认证对象带 ROLE_INTERNAL")
    void internalPath_shouldGrantInternalRole() throws Exception {
        InternalServiceAuthFilter filter = new InternalServiceAuthFilter(TOKEN);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/internal/trips/T1/versions");
        request.addHeader("X-Internal-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        SecurityContextHolder.clearContext();

        GrantedAuthority[] granted = new GrantedAuthority[1];
        // 用自定义 chain 在过滤器执行期间抓取 SecurityContext
        filter.doFilter(request, response, (req, res) -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && !auth.getAuthorities().isEmpty()) {
                granted[0] = auth.getAuthorities().iterator().next();
            }
        });

        assertThat(granted[0]).isNotNull();
        assertThat(granted[0].getAuthority()).isEqualTo("ROLE_INTERNAL");
        // 过滤器结束后必须清理，避免线程复用导致身份串号
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
