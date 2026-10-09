package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.trip.entity.Activity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 活动项数据访问层
 */
@Mapper
public interface ActivityRepository extends BaseMapper<Activity> {

    /**
     * 查询版本的所有活动 (按顺序)
     */
    @Select("SELECT * FROM activities WHERE version_id = #{versionId} ORDER BY seq")
    List<Activity> findByVersionId(@Param("versionId") String versionId);

    /**
     * 查询版本的必去地点
     */
    @Select("SELECT * FROM activities WHERE version_id = #{versionId} AND priority = 'must' AND status = 'scheduled' ORDER BY scheduled_start")
    List<Activity> findMustVisitByVersionId(@Param("versionId") String versionId);

    /**
     * 批量插入活动
     *
     * <p>ISSUE-018：原来这个方法没有任何 SQL 绑定（无注解、无 mapper XML），MyBatis 又是懒解析的 ——
     * 启动期不报错，直到 forkFromVersion → copyActivities 调用它才抛
     * {@code BindingException: Invalid bound statement}，分支接口必现 500。
     * 现在显式写成一条多值 INSERT；列清单按 {@link Activity} 与 activities 表逐列对齐，
     * {@code created_at} 交给列的默认值（{@code CURRENT_TIMESTAMP(6)}）。
     * 注：MyBatis-Plus 的 BaseMapper 没有 insertBatch，也没有对应的自动注射语句。</p>
     *
     * @param list 非空列表（空列表会产生非法 SQL，调用方需先判空）
     * @return 影响行数
     */
    @Insert("<script>" +
            "INSERT INTO activities (" +
            "  id, version_id, seq, poi_id, poi_name, poi_category, poi_location, poi_address," +
            "  activity_type, priority, time_window_start, time_window_end," +
            "  scheduled_start, scheduled_end, duration_min, min_duration, max_duration," +
            "  status, transport_mode, travel_duration_min, notes, slogan" +
            ") VALUES " +
            "<foreach collection='list' item='item' separator=','>" +
            "  (" +
            "    #{item.id}, #{item.versionId}, #{item.seq}, #{item.poiId}, #{item.poiName}," +
            "    #{item.poiCategory}, #{item.poiLocation}, #{item.poiAddress}," +
            "    #{item.activityType}, #{item.priority}, #{item.timeWindowStart}, #{item.timeWindowEnd}," +
            "    #{item.scheduledStart}, #{item.scheduledEnd}, #{item.durationMin}," +
            "    #{item.minDuration}, #{item.maxDuration}," +
            "    #{item.status}, #{item.transportMode}, #{item.travelDurationMin}," +
            "    #{item.notes}, #{item.slogan}" +
            "  )" +
            "</foreach>" +
            "</script>")
    int insertBatch(@Param("list") List<Activity> list);

    /**
     * 删除版本的所有活动
     *
     * <p>ISSUE-018：与 insertBatch 同为无绑定的空壳方法，补齐 @Delete。</p>
     */
    @Delete("DELETE FROM activities WHERE version_id = #{versionId}")
    int deleteByVersionId(@Param("versionId") String versionId);
}