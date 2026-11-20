package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.trip.entity.AssistantMemory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 行程助手动作记忆数据访问层（v1.55.0）。
 */
@Mapper
public interface AssistantMemoryRepository extends BaseMapper<AssistantMemory> {

    /**
     * 取用户在某段行程下最近的记忆（新→旧）。
     *
     * <p>走 {@code idx_memory_user_trip_created} 的最左前缀；{@code deleted_at}
     * 只过滤不参与排序，用户清除后不会再被检索到。
     */
    @Select("""
        SELECT * FROM assistant_memories
        WHERE user_id = #{userId}
          AND trip_id = #{tripId}
          AND deleted_at IS NULL
        ORDER BY created_at DESC, id DESC
        LIMIT #{limit}
        """)
    List<AssistantMemory> findRecentByTrip(@Param("userId") String userId,
                                           @Param("tripId") String tripId,
                                           @Param("limit") int limit);

    /** 软删除一段行程下的全部记忆，返回实际清除条数 */
    @Update("""
        UPDATE assistant_memories
        SET deleted_at = CURRENT_TIMESTAMP(6),
            updated_at = CURRENT_TIMESTAMP(6)
        WHERE user_id = #{userId}
          AND trip_id = #{tripId}
          AND deleted_at IS NULL
        """)
    int softDeleteByTrip(@Param("userId") String userId, @Param("tripId") String tripId);
}
