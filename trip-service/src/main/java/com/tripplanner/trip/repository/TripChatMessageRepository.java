package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.trip.entity.TripChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 行程改稿对话记录数据访问层（v1.41.0 功能 2）
 */
@Mapper
public interface TripChatMessageRepository extends BaseMapper<TripChatMessage> {

    /**
     * 取一段行程的完整对话（时间正序）。
     *
     * <p>走 {@code idx_chat_trip_created}（trip_id, created_at 复合索引）的最左前缀，
     * 不需要再给 trip_id 单独建索引。
     */
    @Select("""
        SELECT * FROM trip_chat_messages
        WHERE trip_id = #{tripId}
        ORDER BY created_at ASC, id ASC
        """)
    List<TripChatMessage> findByTripIdOrderByCreatedAt(@Param("tripId") String tripId);

    /** 清空一段行程的对话（行程重建/重置时用） */
    @Select("DELETE FROM trip_chat_messages WHERE trip_id = #{tripId}")
    int deleteByTripId(@Param("tripId") String tripId);
}
