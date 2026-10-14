package com.tripplanner.plan.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tripplanner.plan.entity.GeocodeCache;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 地理编码缓存数据访问层
 */
@Mapper
public interface GeocodeCacheRepository extends BaseMapper<GeocodeCache> {

    /**
     * 根据查询哈希查找缓存
     */
    @Select("SELECT * FROM geocode_cache WHERE query_hash = #{hash} AND source = #{source}")
    GeocodeCache findByHash(@Param("hash") String hash, @Param("source") String source);

    /**
     * 批量查找缓存。
     *
     * <p>ISSUE-045：原写法是 {@code WHERE query_hash IN (${hashes})} —— {@code ${}} 是
     * MyBatis 的<b>文本替换</b>，参数会被原样拼进 SQL。这里的哈希最终来自用户输入的地点名，
     * 一旦接上批量地理编码就是真实的 SQL 注入点；而同文件的 {@code findByHash} 用的是
     * 预编译的 {@code #{}}，两处写法不一致说明是笔误而非有意。
     * 现改为 {@code <foreach>} + {@code #{}}，每个值都是独立的预编译占位符。
     *
     * <p>入参类型同时从 {@code String} 收紧为 {@code List<String>} —— 原来是让调用方自己
     * 拼好 "{@code 'a','b'}" 这种带引号的字符串，正是注入的温床。
     * 空列表时走 {@code 1 = 0}，而不是生成语法非法的 {@code IN ()}。
     */
    @Select({"<script>",
            "SELECT * FROM geocode_cache WHERE source = #{source}",
            "<if test='hashes != null and hashes.size() &gt; 0'>",
            "  AND query_hash IN",
            "  <foreach collection='hashes' item='hash' open='(' separator=',' close=')'>#{hash}</foreach>",
            "</if>",
            "<if test='hashes == null or hashes.size() == 0'>",
            "  AND 1 = 0",
            "</if>",
            "</script>"})
    List<GeocodeCache> findByHashes(@Param("hashes") List<String> hashes, @Param("source") String source);
}
