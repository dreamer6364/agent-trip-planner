package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.dto.response.TripListResponse;
import com.tripplanner.trip.dto.response.TripResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;

/**
 * ISSUE-059（1.53.0）：公开面的响应脱敏。
 *
 * <p>{@code /api/trips/public} 是<b>匿名可达</b>的批量接口：一次请求能列出几十上百条行程。
 * 它的响应此前把属主的原始输入（{@code rawInput}）、完整解析结果、偏好配置和
 * <b>分享凭据</b>（{@code shareToken}）一起发了出去 ——
 * 其中 shareToken 尤其危险：凭据被公开分发后，属主即使把行程转私密，
 * 此前被抓取到的 token 仍然有效。</p>
 *
 * <p>本用例守住三件事：</p>
 * <ol>
 *   <li>公开列表不含 rawInput / parsedInput / preferences / shareToken；</li>
 *   <li>公开列表仍带 summary（AI 意图摘要）—— 前端卡片靠它显示描述；</li>
 *   <li>属主自己的列表不受影响（自己的原话当然要看得见）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServicePublicExposureTest {

    private static final String TRIP_ID = "T-PUBLIC-059";
    private static final String RAW_INPUT = "11月带老人去成都，对海鲜过敏，酒店要带浴缸";
    private static final String SHARE_TOKEN = "share-token-059-public";

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private TripVersionService versionService;
    @Mock
    private AuthUserClient authUserClient;
    @Mock
    private TripShareService tripShareService;

    private TripService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new TripService(
                tripRepository, versionRepository,
                null, versionService, null,
                new JsonUtils(mapper), mapper,
                null, null,
                authUserClient, tripShareService);
    }

    private Trip publicTrip() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner-1");
        trip.setTitle("成都三日游");
        trip.setRawInput(RAW_INPUT);
        trip.setParsedInput("{\"city\":\"成都\",\"summary\":\"成都三日游，喜欢熊猫和老街，节奏轻松\"}");
        trip.setPreferences("{\"interests\":[\"美食\"],\"shareConfig\":{\"password\":\"$2a$10$secret\"}}");
        trip.setStatus("completed");
        trip.setIsPublic(true);
        trip.setShareToken(SHARE_TOKEN);
        trip.setViewCount(3);
        return trip;
    }

    @Test
    @DisplayName("TC-01 公开列表：不含 rawInput / parsedInput / preferences / shareToken")
    void publicList_shouldNotLeakPrivateFields() {
        Trip trip = publicTrip();
        given(tripRepository.findPublicTrips(0, 20)).willReturn(List.of(trip));
        given(tripRepository.countPublicTrips()).willReturn(1L);
        given(versionRepository.selectList(any())).willReturn(List.of());
        lenient().when(authUserClient.getUserNames(any())).thenReturn(null);

        TripListResponse response = service.listPublicTrips(1, 20, null);
        TripResponse item = response.getItems().get(0);

        assertThat(item.getRawInput()).isNull();
        assertThat(item.getParsedInput()).isNull();
        assertThat(item.getPreferences()).isNull();
        assertThat(item.getShareToken()).isNull();
        // 凭据泄漏是最要命的一条：单独再断言一次，避免后续改动把它带回来
        assertThat(item.getShareToken()).isNotEqualTo(SHARE_TOKEN);
        // 原始输入一个字都不能漏出去
        assertThat(item.getRawInput()).isNotEqualTo(RAW_INPUT);
    }

    @Test
    @DisplayName("TC-02 公开列表：仍带 summary，前端卡片靠它显示描述")
    void publicList_shouldKeepSummary() {
        Trip trip = publicTrip();
        given(tripRepository.findPublicTrips(0, 20)).willReturn(List.of(trip));
        given(tripRepository.countPublicTrips()).willReturn(1L);
        given(versionRepository.selectList(any())).willReturn(List.of());
        lenient().when(authUserClient.getUserNames(any())).thenReturn(null);

        TripListResponse response = service.listPublicTrips(1, 20, null);
        TripResponse item = response.getItems().get(0);

        assertThat(item.getSummary()).isEqualTo("成都三日游，喜欢熊猫和老街，节奏轻松");
        assertThat(item.getTitle()).isEqualTo("成都三日游");
    }

    @Test
    @DisplayName("TC-03 属主自己的列表：rawInput 照常返回（自己的原话当然要看得见）")
    void ownerList_shouldKeepRawInput() {
        Trip trip = publicTrip();
        trip.setUserId("me");
        given(tripRepository.searchTrips("me", null, null, 0, 20)).willReturn(List.of(trip));
        given(tripRepository.countTrips("me", null, null)).willReturn(1L);
        given(versionRepository.selectList(any())).willReturn(List.of());
        lenient().when(authUserClient.getUserNames(any())).thenReturn(null);

        TripListResponse response = service.listTrips("me", 1, 20, null, null);
        TripResponse item = response.getItems().get(0);

        assertThat(item.getRawInput()).isEqualTo(RAW_INPUT);
    }

    @Test
    @DisplayName("TC-04 属主自己的行程详情：shareToken 照常返回（要能自己管理分享）")
    void ownerDetail_shouldKeepShareToken() {
        Trip trip = publicTrip();
        trip.setUserId("me");
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);
        given(versionRepository.findById(any())).willReturn(null);
        given(tripShareService.isPasswordProtected(trip)).willReturn(false);

        TripResponse response = service.getTrip("me", TRIP_ID);

        assertThat(response.getShareToken()).isEqualTo(SHARE_TOKEN);
    }

    @Test
    @DisplayName("TC-05 他人读取的公开行程详情：shareToken / preferences 不出（凭据与属主配置）")
    void publicDetail_shouldNotLeakShareToken() {
        Trip trip = publicTrip();
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);
        given(versionRepository.findById(any())).willReturn(null);
        given(tripShareService.isPasswordProtected(trip)).willReturn(false);

        TripResponse response = service.getTrip("someone-else", TRIP_ID);

        assertThat(response.getShareToken()).isNull();
        assertThat(response.getPreferences()).isNull();
        // 行程本身是属主主动公开的，描述照常返回
        assertThat(response.getRawInput()).isEqualTo(RAW_INPUT);
    }

    @Test
    @DisplayName("TC-06 分享页：内容照常返回，但不再回显 shareToken（调用方已在 URL 里拿着它）")
    void sharedResponse_shouldNotEchoShareToken() {
        Trip trip = publicTrip();
        trip.setIsPublic(false);
        given(tripShareService.validateShareAccess(any(), any())).willReturn(trip);
        given(versionRepository.findById(any())).willReturn(null);

        TripResponse response = service.getByShareToken(SHARE_TOKEN, null);

        assertThat(response.getShareToken()).isNull();
        assertThat(response.getRawInput()).isEqualTo(RAW_INPUT);
        assertThat(response.getTitle()).isEqualTo("成都三日游");
    }

    @Test
    @DisplayName("TC-07 分享页响应里不含 shareConfig（密码哈希不外泄）")
    void sharedResponse_shouldNotLeakShareConfig() {
        Trip trip = publicTrip();
        trip.setIsPublic(false);
        given(tripShareService.validateShareAccess(any(), any())).willReturn(trip);
        given(versionRepository.findById(any())).willReturn(null);

        TripResponse response = service.getByShareToken(SHARE_TOKEN, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> prefs = (Map<String, Object>) response.getPreferences();
        assertThat(prefs).containsKey("interests");
        assertThat(prefs).doesNotContainKey("shareConfig");
        assertThat(prefs.toString()).doesNotContain("secret");
    }
}
