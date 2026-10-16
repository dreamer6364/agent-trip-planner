package com.tripplanner.trip.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.trip.entity.Activity;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-016：版本创建按规划任务 ID 幂等
 *
 * <p>Kafka 重投时 worker 侧的 Redis 守卫可能已过期或 Redis 不可用，
 * 这里用 {@code solver_meta.$.taskId} 在数据库层面兜住最后一关：
 * 同一个 taskId 只应对应一个行程版本。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InternalControllerIdempotencyTest {

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private ActivityRepository activityRepository;

    private InternalController controller;

    private static final String TRIP_ID = "TRIP1";
    private static final String TASK_ID = "TASK1";

    @BeforeEach
    void setUp() {
        controller = new InternalController(tripRepository, versionRepository, activityRepository,
                new ObjectMapper());
    }

    private static Map<String, Object> body(String taskId) {
        return Map.of(
                "baseVersionId", "V0",
                "status", "completed",
                "activities", List.of(Map.of("seq", 0, "poiName", "故宫", "durationMin", 120)),
                "routes", List.of(),
                "conflicts", List.of(),
                "stats", Map.of("totalDurationMin", 120),
                "solverMeta", taskId == null
                        ? Map.of("algorithm", "LLM")
                        : Map.of("algorithm", "LLM", "taskId", taskId));
    }

    @Test
    @DisplayName("首次落库：正常新建版本，并插入活动行")
    void shouldCreateVersionOnFirstPersist() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setTimeStart(java.time.LocalDateTime.of(2026, 5, 1, 9, 0));
        given(versionRepository.findLatestByTaskId(TRIP_ID, TASK_ID)).willReturn(null);
        given(versionRepository.findLatestByTripId(TRIP_ID)).willReturn(null);
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);

        ResponseEntity<Map<String, Object>> resp = controller.createVersion(TRIP_ID, body(TASK_ID));

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody()).containsKey("versionId");
        assertThat(resp.getBody()).doesNotContainKey("idempotent");
        verify(versionRepository).insert(any(TripVersion.class));
        verify(activityRepository).insert(any(Activity.class));
    }

    @Test
    @DisplayName("重投命中同一 taskId：返回已有版本，不再 INSERT 新版本")
    void shouldReturnExistingVersionOnRedelivery() {
        TripVersion existing = new TripVersion();
        existing.setId("V1");
        existing.setTripId(TRIP_ID);
        existing.setVersionNum(1);
        given(versionRepository.findLatestByTaskId(TRIP_ID, TASK_ID)).willReturn(existing);

        ResponseEntity<Map<String, Object>> resp = controller.createVersion(TRIP_ID, body(TASK_ID));

        assertThat(resp.getBody()).containsEntry("versionId", "V1")
                .containsEntry("versionNum", 1)
                .containsEntry("idempotent", true);
        verify(versionRepository, never()).insert(any(TripVersion.class));
        verify(activityRepository, never()).insert(any(Activity.class));
        verify(versionRepository, never()).findLatestByTripId(anyString());
    }

    @Test
    @DisplayName("没有 taskId（老版本 worker / 手工落库）时不做幂等，行为不变")
    void shouldCreateNormallyWithoutTaskId() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        given(versionRepository.findLatestByTripId(TRIP_ID)).willReturn(null);
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);

        ResponseEntity<Map<String, Object>> resp = controller.createVersion(TRIP_ID, body(null));

        assertThat(resp.getBody()).containsKey("versionId");
        verify(versionRepository, never()).findLatestByTaskId(anyString(), anyString());
        verify(versionRepository).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("带 taskId 但 solverMeta 里是空串：视为无 taskId，不做幂等")
    void shouldIgnoreBlankTaskId() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        given(versionRepository.findLatestByTripId(TRIP_ID)).willReturn(null);
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);

        controller.createVersion(TRIP_ID, body("   "));

        verify(versionRepository, never()).findLatestByTaskId(anyString(), anyString());
        verify(versionRepository).insert(any(TripVersion.class));
    }
}
