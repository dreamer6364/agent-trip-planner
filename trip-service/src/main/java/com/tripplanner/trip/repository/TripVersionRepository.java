package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.trip.entity.TripVersion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 行程版本数据访问层
 */
@Mapper
public interface TripVersionRepository extends BaseMapper<TripVersion> {

    /**
     * 查询行程的版本历史
     */
    @Select("""
        SELECT * FROM trip_versions 
        WHERE trip_id = #{tripId}
        ORDER BY version_num DESC
        LIMIT #{offset}, #{size}
        """)
    List<TripVersion> findByTripId(@Param("tripId") String tripId, @Param("offset") int offset, @Param("size") int size);

    /**
     * 统计版本数
     */
    @Select("SELECT COUNT(1) FROM trip_versions WHERE trip_id = #{tripId}")
    long countByTripId(@Param("tripId") String tripId);

    /**
     * 获取最新版本
     */
    @Select("SELECT * FROM trip_versions WHERE trip_id = #{tripId} ORDER BY version_num DESC LIMIT 1")
    TripVersion findLatestByTripId(@Param("tripId") String tripId);

    /**
     * 获取指定版本
     */
    @Select("SELECT * FROM trip_versions WHERE trip_id = #{tripId} AND version_num = #{versionNum}")
    TripVersion findByTripIdAndVersionNum(@Param("tripId") String tripId, @Param("versionNum") int versionNum);

    /**
     * 获取当前生效版本
     */
    @Select("SELECT * FROM trip_versions WHERE id = #{versionId}")
    TripVersion findById(@Param("versionId") String versionId);

    /**
     * 按规划任务 ID 查找该任务已产出的版本（ISSUE-016 幂等兜底）
     *
     * <p>Kafka 重投时 worker 侧的 Redis 守卫可能已经过期或 Redis 不可用，
     * 这里用 {@code solver_meta.$.taskId} 在数据库层面兜住最后一关：
     * 同一个 taskId 只应对应一个版本。</p>
     *
     * <p>无索引、按 trip_id 扫描该行程的全部版本（量级很小），可接受。
     * solver_meta 是 JSON 列，NULL 时 JSON_EXTRACT 返回 NULL，不会报错。</p>
     */
    @Select("""
        SELECT * FROM trip_versions
        WHERE trip_id = #{tripId}
          AND JSON_UNQUOTE(JSON_EXTRACT(solver_meta, '$.taskId')) = #{taskId}
        ORDER BY version_num DESC
        LIMIT 1
        """)
    TripVersion findLatestByTaskId(@Param("tripId") String tripId, @Param("taskId") String taskId);

    /**
     * 查询版本树 (父版本及其子版本)
     */
    @Select("SELECT * FROM trip_versions WHERE trip_id = #{tripId} AND (id = #{versionId} OR parent_version_id = #{versionId}) ORDER BY version_num")
    List<TripVersion> findVersionTree(@Param("tripId") String tripId, @Param("versionId") String versionId);
}