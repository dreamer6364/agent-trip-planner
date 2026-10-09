package com.tripplanner.trip.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.entity.Activity;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-018：fork 链路上的活动项复制（copyActivities → ActivityRepository.insertBatch）。
 *
 * <p>insertBatch 曾经没有任何 SQL 绑定（无 @Insert、项目无 mapper XML），MyBatis 懒解析让它在
 * 启动期完全隐身，只在 fork 真正调用时抛 {@code BindingException: Invalid bound statement} → 500。
 * 这里锁定 Service 侧的调用契约：调用了、换了 id、换了 versionId、顺序不变。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripVersionServiceForkActivitiesTest {

    private static final String OWNER = "iss018-owner";
    private static final String TRIP = "T-018";
    private static final String SOURCE_VERSION = "V-018-SRC";

    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private TripRepository tripRepository;
    @Mock
    private ActivityRepository activityRepository;
    @Mock
    private TripEventPublisher eventPublisher;
    @Mock
    private SloganService sloganService;

    private TripVersionService service;

    @BeforeEach
    void setUp() {
        JsonUtils jsonUtils = new JsonUtils(new com.fasterxml.jackson.databind.ObjectMapper());
        service = new TripVersionService(versionRepository, tripRepository, activityRepository,
                eventPublisher, sloganService, jsonUtils);
        given(tripRepository.selectById(TRIP)).willReturn(trip());
        given(versionRepository.findById(SOURCE_VERSION)).willReturn(version());
    }

    @Test
    @DisplayName("TC-01 源版本有活动：全部复制到新版本，且换新 id / 换 versionId")
    void fork_shouldCopyActivitiesWithNewIds() {
        given(activityRepository.findByVersionId(SOURCE_VERSION))
                .willReturn(List.of(act("A1", SOURCE_VERSION, 1, "故宫"),
                        act("A2", SOURCE_VERSION, 2, "天坛"),
                        act("A3", SOURCE_VERSION, 3, "颐和园")));

        service.forkFromVersion(OWNER, TRIP, SOURCE_VERSION, null);

        String newVersionId = capturedNewVersionId();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Activity>> captor = ArgumentCaptor.forClass(List.class);
        verify(activityRepository).insertBatch(captor.capture());
        List<Activity> copied = captor.getValue();

        assertThat(copied).hasSize(3);
        assertThat(copied).extracting(Activity::getVersionId).containsOnly(newVersionId);
        assertThat(copied).extracting(Activity::getId)
                .doesNotContain("A1", "A2", "A3")
                .doesNotHaveDuplicates();
        assertThat(copied).extracting(Activity::getPoiName)
                .containsExactly("故宫", "天坛", "颐和园");
        assertThat(copied).extracting(Activity::getSeq).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("TC-02 源版本无活动：不走批量插入（空列表会生成非法 SQL）")
    void fork_withoutActivities_shouldSkipBatchInsert() {
        given(activityRepository.findByVersionId(SOURCE_VERSION)).willReturn(List.of());

        service.forkFromVersion(OWNER, TRIP, SOURCE_VERSION, null);

        verify(activityRepository, never()).insertBatch(anyList());
    }

    @Test
    @DisplayName("TC-03 复制时保留结果内容（时间、时长、优先级、状态）")
    void fork_shouldPreserveActivityPayload() {
        Activity source = act("A9", SOURCE_VERSION, 1, "景山");
        source.setScheduledStart(java.time.LocalDateTime.of(2026, 5, 1, 10, 0));
        source.setScheduledEnd(java.time.LocalDateTime.of(2026, 5, 1, 11, 30));
        source.setDurationMin(90);
        source.setPriority("must");
        source.setStatus("scheduled");
        source.setTransportMode("walk");
        given(activityRepository.findByVersionId(SOURCE_VERSION)).willReturn(List.of(source));

        service.forkFromVersion(OWNER, TRIP, SOURCE_VERSION, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Activity>> captor = ArgumentCaptor.forClass(List.class);
        verify(activityRepository).insertBatch(captor.capture());
        Activity copy = captor.getValue().get(0);

        assertThat(copy.getScheduledStart()).isEqualTo(source.getScheduledStart());
        assertThat(copy.getScheduledEnd()).isEqualTo(source.getScheduledEnd());
        assertThat(copy.getDurationMin()).isEqualTo(90);
        assertThat(copy.getPriority()).isEqualTo("must");
        assertThat(copy.getStatus()).isEqualTo("scheduled");
        assertThat(copy.getTransportMode()).isEqualTo("walk");
    }

    private String capturedNewVersionId() {
        ArgumentCaptor<TripVersion> versionCaptor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(versionCaptor.capture());
        return versionCaptor.getValue().getId();
    }

    private static Trip trip() {
        Trip trip = new Trip();
        trip.setId(TRIP);
        trip.setUserId(OWNER);
        trip.setIsPublic(false);
        trip.setTitle("原始行程");
        trip.setRawInput("原始需求");
        return trip;
    }

    private static TripVersion version() {
        TripVersion version = new TripVersion();
        version.setId(SOURCE_VERSION);
        version.setTripId(TRIP);
        version.setVersionNum(1);
        version.setActivities("[]");
        version.setRoutes("[]");
        version.setStats("{}");
        return version;
    }

    private static Activity act(String id, String versionId, int seq, String name) {
        Activity a = new Activity();
        a.setId(id);
        a.setVersionId(versionId);
        a.setSeq(seq);
        a.setPoiName(name);
        a.setActivityType("visit");
        a.setPriority("recommended");
        a.setDurationMin(60);
        a.setStatus("scheduled");
        return a;
    }
}
