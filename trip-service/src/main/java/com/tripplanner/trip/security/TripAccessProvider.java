package com.tripplanner.trip.security;

import com.tripplanner.common.security.ResourceAccess;
import com.tripplanner.common.security.ResourceAccessProvider;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.service.TripShareService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Optional;

/**
 * 行程资源的属主查询器
 *
 * <p>把 {@code @RequirePermission(resourceId = "#id")} 里的行程 ID 换成真实的
 * {@code trips.user_id} 与 {@code is_public}，让 common-module 的权限评估有据可依（ISSUE-006）。</p>
 *
 * <p>资源不存在时返回 {@link Optional#empty()}，由评估服务按拒绝处理 ——
 * 不存在的资源既不暴露存在性，也不因"查不到"而放行。</p>
 *
 * @author TripForge Team
 * @since 1.38.6
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TripAccessProvider implements ResourceAccessProvider {

    private final TripRepository tripRepository;
    private final TripShareService tripShareService;

    @Override
    public String resourceType() {
        return "trip";
    }

    @Override
    public Optional<ResourceAccess> findAccess(String resourceId) {
        if (!StringUtils.hasText(resourceId)) {
            return Optional.empty();
        }
        Trip trip = tripRepository.selectById(resourceId);
        if (trip == null) {
            return Optional.empty();
        }
        boolean publicReadable = Boolean.TRUE.equals(trip.getIsPublic())
                && !tripShareService.isPasswordProtected(trip);
        return Optional.of(ResourceAccess.of(trip.getUserId(), publicReadable));
    }
}
