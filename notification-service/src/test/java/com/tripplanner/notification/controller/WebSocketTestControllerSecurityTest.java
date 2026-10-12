package com.tripplanner.notification.controller;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.notification.service.WebSocketSessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * WebSocket 调试端点的越权回归测试
 *
 * <p>ISSUE-031：这些端点此前只要求“登录”。其中 {@code /broadcast} 能向 {@code /topic/system}
 * 推送系统公告 —— 也就是向全体在线用户推送伪造公告；{@code /kickout} 能踢掉用户全部会话。</p>
 */
@ExtendWith(MockitoExtension.class)
class WebSocketTestControllerSecurityTest {

    @Mock
    private WebSocketSessionManager sessionManager;

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    private WebSocketTestController controller() {
        return new WebSocketTestController(sessionManager, messagingTemplate);
    }

    private JwtAuthenticationToken token(String userId, String... authorities) {
        return new JwtAuthenticationToken(userId, "u@example.com", "u",
                java.util.Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    }

    @Test
    @DisplayName("整类默认不注册：必须显式 ws.test.enabled=true 才装配")
    void controllerIsOptIn() {
        ConditionalOnProperty ann = WebSocketTestController.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(ann).as("缺少 @ConditionalOnProperty：调试端点会在生产环境被注册").isNotNull();
        assertThat(ann.name()).containsExactly("ws.test.enabled");
        assertThat(ann.havingValue()).isEqualTo("true");
        assertThat(ann.matchIfMissing()).isFalse();
    }

    @Test
    @DisplayName("普通用户广播系统公告 → 403，且不真的发出去")
    void normalUserCannotBroadcast() {
        assertThatThrownBy(() -> controller().testBroadcast(token("U1", "ROLE_USER"), "假的公告"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(403);

        verify(sessionManager, never()).broadcast(anyString(), anyObject());
        verifyNoInteractions(messagingTemplate);
    }

    @Test
    @DisplayName("管理员可以广播（功能本身保留给联调用）")
    void adminCanBroadcast() {
        controller().testBroadcast(token("A1", "ROLE_ADMIN"), "维护通知");

        verify(sessionManager).broadcast(eq("/topic/system"), anyObject());
    }

    @Test
    @DisplayName("未认证 → 401")
    void unauthenticatedIsRejected() {
        assertThatThrownBy(() -> controller().testBroadcast(null, "假的公告"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(401);

        verifyNoInteractions(sessionManager);
    }

    @Test
    @DisplayName("无任何角色的身份 → 403（网关漏转发 X-User-Roles 时不能放行）")
    void identityWithoutRolesIsRejected() {
        assertThatThrownBy(() -> controller().testBroadcast(token("U1"), "假的公告"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(403);

        verifyNoInteractions(sessionManager);
    }

    @Test
    @DisplayName("进度推送按当前登录者定向：网关身份是 JwtAuthenticationToken，不再是 NPE")
    void progressTargetsAuthenticatedUser() {
        controller().testProgress(token("A1", "ROLE_ADMIN"), 60, "SOLVE");

        verify(sessionManager).sendToUser(eq("A1"), eq("/queue/progress"), anyObject());
    }

    @Test
    @DisplayName("踢出会话同样需要管理员")
    void kickoutRequiresAdmin() {
        assertThatThrownBy(() -> controller().testKickout(token("U1", "ROLE_USER")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(403);

        verify(sessionManager, never()).kickoutUser(anyString());
    }

    private static Object anyObject() {
        return org.mockito.ArgumentMatchers.any();
    }
}
