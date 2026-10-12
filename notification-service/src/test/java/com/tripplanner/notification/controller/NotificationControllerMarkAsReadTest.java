package com.tripplanner.notification.controller;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.notification.service.NotificationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 通知控制器 markAsRead 的归属校验
 *
 * <p>ISSUE-031：控制器此前把 userId 取出来只用于判空，随后原样传给 Service，
 * 而 Service 根本没把它带进 SQL。这里锁死“用的是当前登录者、而不是请求体里声称的身份”。</p>
 */
@ExtendWith(MockitoExtension.class)
class NotificationControllerMarkAsReadTest {

    @Mock
    private NotificationService notificationService;

    private NotificationController controller() {
        return new NotificationController(notificationService);
    }

    private JwtAuthenticationToken token(String userId) {
        return new JwtAuthenticationToken(userId, "u@example.com", "u",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    @DisplayName("批量已读：用的是当前登录者的 userId")
    void markAsReadUsesAuthenticatedUserId() {
        ResponseEntity<?> res = controller().markAsRead(token("U1"), List.of("N1", "N2"));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        verify(notificationService).markAsRead("U1", List.of("N1", "N2"));
    }

    @Test
    @DisplayName("单条已读：同样以当前登录者为准")
    void markOneAsReadUsesAuthenticatedUserId() {
        controller().markOneAsRead(token("U1"), "N1");

        verify(notificationService).markAsRead("U1", List.of("N1"));
    }

    @Test
    @DisplayName("未认证：401，且不落到业务层")
    void unauthenticatedIsRejected() {
        assertThatThrownBy(() -> controller().markAsRead(null, List.of("N1")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(401);

        verifyNoInteractions(notificationService);
    }

    @Test
    @DisplayName("userId 为空串：401（网关漏转发身份头时不能落到业务层）")
    void blankUserIdIsRejected() {
        assertThatThrownBy(() -> controller().markAsRead(token("  "), List.of("N1")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(401);

        verifyNoInteractions(notificationService);
    }
}
