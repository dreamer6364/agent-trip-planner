package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.trip.entity.Trip;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 行程数据访问层
 */
@Mapper
public interface TripRepository extends BaseMapper<Trip> {

    /**
     * 分页查询用户行程（ISSUE-021, 1.38.21：{@code keyword} 与 {@code status} 统一在 SQL 层过滤）。
     *
     * <p>此前 status 过滤是在 {@code LIMIT offset,size} 之后做内存过滤：
     * SQL 只先取一页，过滤后本页可能只剩一两条，而 {@code total} 还被改写成"本页过滤后的条数"，
     * 于是总数错、页码错，且落在后续页的目标状态行程永久不可达。
     *
     * @param userId  行程属主
     * @param keyword 标题/原始输入的关键字；为 null 或空时不参与过滤
     * @param status  行程状态（planning/completed/draft/failed…）；为 null 或空时不参与过滤
     * @param offset  偏移量
     * @param size    每页条数
     */
    @Select("""
        <script>
        SELECT * FROM trips
        WHERE user_id = #{userId} AND status NOT IN ('deleted', 'archived')
        <if test="status != null and status != ''">AND status = #{status}</if>
        <if test="keyword != null and keyword != ''">
            AND (title LIKE CONCAT('%', #{keyword}, '%') OR raw_input LIKE CONCAT('%', #{keyword}, '%'))
        </if>
        ORDER BY created_at DESC
        LIMIT #{offset}, #{size}
        </script>
        """)
    List<Trip> searchTrips(@Param("userId") String userId, @Param("keyword") String keyword,
                           @Param("status") String status, @Param("offset") int offset, @Param("size") int size);

    /**
     * 统计用户行程数（过滤条件与 {@link #searchTrips} 完全一致，保证 items / total 同源）
     */
    @Select("""
        <script>
        SELECT COUNT(1) FROM trips
        WHERE user_id = #{userId} AND status NOT IN ('deleted', 'archived')
        <if test="status != null and status != ''">AND status = #{status}</if>
        <if test="keyword != null and keyword != ''">
            AND (title LIKE CONCAT('%', #{keyword}, '%') OR raw_input LIKE CONCAT('%', #{keyword}, '%'))
        </if>
        </script>
        """)
    long countTrips(@Param("userId") String userId, @Param("keyword") String keyword,
                    @Param("status") String status);

    /**
     * 查询公开分享行程
     */
    @Select("""
        SELECT * FROM trips 
        WHERE is_public = true AND status = 'completed'
        AND (
            preferences IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = 'NULL'
            OR JSON_UNQUOTE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = ''
        )
        ORDER BY created_at DESC
        LIMIT #{offset}, #{size}
        """)
    List<Trip> findPublicTrips(@Param("offset") int offset, @Param("size") int size);

    /**
     * 统计公开行程数
     */
    @Select("""
        SELECT COUNT(1) FROM trips
        WHERE is_public = true AND status = 'completed'
        AND (
            preferences IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = 'NULL'
            OR JSON_UNQUOTE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = ''
        )
        """)
    long countPublicTrips();

    /**
     * 搜索公开行程（标题/描述/当前版本行程内地点名模糊匹配）
     */
    @Select("""
        SELECT * FROM trips 
        WHERE is_public = true AND status = 'completed'
        AND (
            preferences IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = 'NULL'
            OR JSON_UNQUOTE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = ''
        )
        AND (
            title LIKE CONCAT('%', #{keyword}, '%')
            OR raw_input LIKE CONCAT('%', #{keyword}, '%')
            OR EXISTS (
                SELECT 1 FROM trip_versions v
                WHERE v.id = trips.current_version_id
                AND JSON_SEARCH(v.activities, 'one', CONCAT('%', #{keyword}, '%')) IS NOT NULL
            )
        )
        ORDER BY created_at DESC
        LIMIT #{offset}, #{size}
        """)
    List<Trip> searchPublicTrips(@Param("keyword") String keyword, @Param("offset") int offset, @Param("size") int size);

    /**
     * 统计搜索公开行程结果数
     */
    @Select("""
        SELECT COUNT(1) FROM trips 
        WHERE is_public = true AND status = 'completed'
        AND (
            preferences IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) IS NULL
            OR JSON_TYPE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = 'NULL'
            OR JSON_UNQUOTE(JSON_EXTRACT(preferences, '$.shareConfig.password')) = ''
        )
        AND (
            title LIKE CONCAT('%', #{keyword}, '%')
            OR raw_input LIKE CONCAT('%', #{keyword}, '%')
            OR EXISTS (
                SELECT 1 FROM trip_versions v
                WHERE v.id = trips.current_version_id
                AND JSON_SEARCH(v.activities, 'one', CONCAT('%', #{keyword}, '%')) IS NOT NULL
            )
        )
        """)
    long countPublicTripsByKeyword(@Param("keyword") String keyword);

    /**
     * 根据分享 token 查询
     */
    // is_public 只控制公开列表/按 ID 访问；密码分享必须 is_public=false，
    // 因此 token 查询不能再要求 is_public=true，否则新密码链接永远打不开。
    @Select("SELECT * FROM trips WHERE share_token = #{token}")
    Trip findByShareToken(@Param("token") String token);

    /**
     * 查询用户名下标题以指定城市开头的行程（自动生成默认名称时用于同城序号排号，1.36.0）
     */
    @Select("""
        SELECT id, title FROM trips
        WHERE user_id = #{userId} AND status NOT IN ('deleted', 'archived')
        AND title LIKE CONCAT(#{city}, '%')
        """)
    List<Trip> findTitlesByUserCity(@Param("userId") String userId, @Param("city") String city);
}