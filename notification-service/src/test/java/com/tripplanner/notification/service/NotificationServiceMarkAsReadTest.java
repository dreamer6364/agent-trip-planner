package com.tripplanner.notification.service;

import com.tripplanner.notification.entity.Notification;
import com.tripplanner.notification.repository.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 标记已读的越权回归测试
 *
 * <p>ISSUE-031：修复前 {@code markAsRead} 拿着 userId 却只用它判断“有没有登录”，
 * 从不把它传给 SQL —— 请求体里放谁的通知 id 就改谁的。这里锁死两件事：
 * userId 一定被传到仓储层；命中 0 行时按“忽略”处理而不是报错。</p>
 */
@ExtendWith(MockitoExtension.class)
class NotificationServiceMarkAsReadTest {

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private WebSocketSessionManager sessionManager;

    private NotificationService service;

    @BeforeEach
    void setUp() {
        // 标记已读路径不碰 JsonUtils，传 null 即可，避免 mock 一个 final 类
        service = new NotificationService(notificationRepository, sessionManager, null);
    }

    @Test
    @DisplayName("markAsRead 把 userId 透传到 SQL（修复前根本不传）")
    void markAsReadPassesUserIdToSql() {
        given(notificationRepository.updateReadByIds(eq("U1"), eq(List.of("N1", "N2")), eq(true)))
                .willReturn(2);

        int updated = service.markAsRead("U1", List.of("N1", "N2"));

        assertThat(updated).isEqualTo(2);
        verify(notificationRepository).updateReadByIds("U1", List.of("N1", "N2"), true);
    }

    @Test
    @DisplayName("传入他人通知 id：SQL 命中 0 行，攻击者的请求什么也改不动")
    void othersNotificationIdsUpdateNothing() {
        // 仓储返回 0 即模拟“带了 user_id 条件后没有一行匹配”
        given(notificationRepository.updateReadByIds(eq("ATTACKER"), anyList(), eq(true)))
                .willReturn(0);

        int updated = service.markAsRead("ATTACKER", List.of("VICTIM-N1", "VICTIM-N2"));

        assertThat(updated).isZero();
        verify(notificationRepository).updateReadByIds(eq("ATTACKER"), eq(List.of("VICTIM-N1", "VICTIM-N2")), eq(true));
    }

    @Test
    @DisplayName("空列表 / null 不打到数据库")
    void emptyOrNullDoesNotHitSql() {
        assertThat(service.markAsRead("U1", List.of())).isZero();
        assertThat(service.markAsRead("U1", null)).isZero();

        verifyNoInteractions(notificationRepository);
    }

    @Test
    @DisplayName("markAllAsRead 同样带上 userId（id 已由未读查询限定，多一层属主条件不花成本）")
    void markAllAsReadScopedByUser() {
        Notification n1 = new Notification();
        n1.setId("N1");
        given(notificationRepository.findUnreadByUserId("U1", 1000)).willReturn(List.of(n1));
        given(notificationRepository.updateReadByIds(eq("U1"), eq(List.of("N1")), eq(true))).willReturn(1);

        assertThat(service.markAllAsRead("U1")).isEqualTo(1);
    }

    @Test
    @DisplayName("没有未读时不执行 UPDATE")
    void markAllAsReadNoUnread() {
        given(notificationRepository.findUnreadByUserId("U1", 1000)).willReturn(List.of());

        assertThat(service.markAllAsRead("U1")).isZero();
        verify(notificationRepository, never()).updateReadByIds(anyString(), anyList(), anyBoolean());
    }
}
