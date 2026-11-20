package com.tripplanner.trip.security;

import com.tripplanner.common.security.ResourceAccess;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.service.TripShareService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 行程属主查询器（ISSUE-006）
 *
 * <p>它把 {@code @RequirePermission(resourceId = "#id")} 里的行程 ID 换成真实的
 * user_id / is_public，是资源级校验能落地的取数来源。</p>
 */
@ExtendWith(MockitoExtension.class)
class TripAccessProviderTest {

    @Mock
    private TripRepository tripRepository;

    @Mock
    private TripShareService tripShareService;

    @InjectMocks
    private TripAccessProvider provider;

    @Test
    @DisplayName("TC-01 资源类型为 trip")
    void resourceType_shouldBeTrip() {
        assertThat(provider.resourceType()).isEqualTo("trip");
    }

    @Test
    @DisplayName("TC-02 返回真实属主与公开标记")
    void findAccess_shouldReturnOwnerAndPublicFlag() {
        when(tripRepository.selectById("t1")).thenReturn(trip("t1", "u-1", true));

        Optional<ResourceAccess> access = provider.findAccess("t1");

        assertThat(access).isPresent();
        assertThat(access.get().isOwner("u-1")).isTrue();
        assertThat(access.get().isOwner("u-2")).isFalse();
        assertThat(access.get().isPublicReadable()).isTrue();
    }

    @Test
    @DisplayName("TC-03 行程不存在 → empty（由评估服务按拒绝处理）")
    void findAccess_missingTrip_shouldBeEmpty() {
        when(tripRepository.selectById("nope")).thenReturn(null);

        assertThat(provider.findAccess("nope")).isEmpty();
    }

    @Test
    @DisplayName("TC-04 空 / 空白 ID → empty，不查库")
    void findAccess_blankId_shouldBeEmpty() {
        assertThat(provider.findAccess(null)).isEmpty();
        assertThat(provider.findAccess("")).isEmpty();
        assertThat(provider.findAccess("   ")).isEmpty();
    }

    @Test
    @DisplayName("TC-05 is_public 为 null 时按非公开处理")
    void findAccess_nullPublicFlag_shouldBePrivate() {
        when(tripRepository.selectById("t2")).thenReturn(trip("t2", "u-1", null));

        assertThat(provider.findAccess("t2")).isPresent();
        assertThat(provider.findAccess("t2").get().isPublicReadable()).isFalse();
    }

    @Test
    @DisplayName("TC-06 旧数据 is_public=true 但有密码 → 不可公开读取")
    void findAccess_passwordProtectedLegacyShare_shouldBePrivate() {
        when(tripRepository.selectById("t3")).thenReturn(trip("t3", "u-1", true));
        when(tripShareService.isPasswordProtected(any(Trip.class))).thenReturn(true);

        assertThat(provider.findAccess("t3")).isPresent();
        assertThat(provider.findAccess("t3").get().isPublicReadable()).isFalse();
    }

    private Trip trip(String id, String userId, Boolean isPublic) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId(userId);
        trip.setIsPublic(isPublic);
        return trip;
    }
}
