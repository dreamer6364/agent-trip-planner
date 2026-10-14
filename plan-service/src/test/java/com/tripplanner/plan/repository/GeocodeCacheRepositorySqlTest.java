package com.tripplanner.plan.repository;

import com.tripplanner.plan.entity.GeocodeCache;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GeocodeCacheRepository 批量查询的 SQL 注入守卫（ISSUE-045）
 *
 * <p>原写法 {@code WHERE query_hash IN (${hashes})} 用的是 MyBatis 的<b>文本替换</b>：
 * 参数会被原样拼进 SQL。这里的哈希由用户输入的地点名算出来，一旦接上批量地理编码
 * 就是真实的注入点（同文件的 {@code findByHash} 用的是预编译的 {@code #{}}）。
 *
 * <p>本测试不是扫源码文本，而是让 MyBatis 真正解析注解、用带注入载荷的参数生成
 * {@link BoundSql}，断言载荷出现在<b>绑定参数</b>里而不是 SQL 文本里 ——
 * 这样"改回 ${} 但仍然保留了某个字符串常量"之类的小聪明骗不过去。
 */
class GeocodeCacheRepositorySqlTest {

    private static final String STATEMENT =
            "com.tripplanner.plan.repository.GeocodeCacheRepository.findByHashes";

    /** 经典注入载荷：闭合引号后追加永真条件并注释掉尾巴 */
    private static final String INJECTION = "x') OR 1=1 -- ";

    private static Configuration configuration;
    private static MappedStatement statement;

    @BeforeAll
    static void setUp() {
        configuration = new Configuration();
        configuration.addMapper(GeocodeCacheRepository.class);
        statement = configuration.getMappedStatement(STATEMENT);
    }

    /**
     * 按名字查找方法（不按参数类型）：修复前签名是 {@code String hashes}，
     * 按类型查找会直接抛 NoSuchMethodException，反而看不清是哪条断言守住了注入点。
     */
    private static Method findByHashesMethod() {
        for (Method m : GeocodeCacheRepository.class.getDeclaredMethods()) {
            if ("findByHashes".equals(m.getName())) {
                return m;
            }
        }
        throw new AssertionError("找不到 findByHashes 方法");
    }

    private static BoundSql boundSql(List<String> hashes, String source) {
        Map<String, Object> params = new HashMap<>();
        params.put("hashes", hashes);
        params.put("source", source);
        return statement.getBoundSql(params);
    }

    // ==================== 注解静态检查 ====================

    @Test
    @DisplayName("注解 SQL - 不得出现 ${} 文本替换")
    void annotationSql_shouldNotContainTextSubstitution() throws Exception {
        Method m = findByHashesMethod();
        Select select = m.getAnnotation(Select.class);
        assertTrue(select != null, "findByHashes 必须有 @Select 注解");
        for (String part : select.value()) {
            assertFalse(part.contains("${"),
                    "SQL 里出现 ${} 文本替换（注入点），片段: " + part);
        }
    }

    @Test
    @DisplayName("注解 SQL - 必须使用 foreach + #{} 预编译")
    void annotationSql_shouldUseForeachWithPreparedParams() throws Exception {
        Method m = findByHashesMethod();
        String sql = String.join(" ", m.getAnnotation(Select.class).value());
        assertTrue(sql.contains("<foreach"), "应改用 foreach 展开 IN 列表，实际: " + sql);
        assertTrue(sql.contains("#{hash}"), "每个哈希都应是预编译占位符，实际: " + sql);
    }

    @Test
    @DisplayName("方法签名 - 入参应是 List<String> 而非由调用方拼好的字符串")
    void methodSignature_shouldTakeList() throws Exception {
        Method m = findByHashesMethod();
        Type[] generic = m.getGenericParameterTypes();
        assertEquals("java.util.List<java.lang.String>", generic[0].getTypeName(),
                "入参从 String 收紧为 List<String> 才能杜绝调用方自己拼 'a','b'");
        assertEquals(2, m.getParameterCount(), "findByHashes 应只接受 hashes 与 source 两个参数");
        Param p = (Param) m.getParameterAnnotations()[0][0];
        assertEquals("hashes", p.value());
    }

    // ==================== 真实生成 SQL ====================

    @Test
    @DisplayName("绑定 SQL - 注入载荷必须作为参数绑定，不得出现在 SQL 文本里")
    void boundSql_shouldParameterizeInjectionPayload() {
        BoundSql bs = boundSql(List.of(INJECTION, "normal-hash"), "amap");
        String sql = bs.getSql();

        assertFalse(sql.contains("OR 1=1"), "注入载荷被拼进了 SQL: " + sql);
        assertFalse(sql.contains("--"), "注释符被拼进了 SQL: " + sql);
        assertFalse(sql.contains("x')"), "引号闭合片段被拼进了 SQL: " + sql);

        // 载荷应作为绑定参数存在：foreach 展开的每一项会放进 BoundSql 的附加参数里，
        // 键形如 __frch_hash_0 / __frch_hash_1
        List<String> boundValues = new java.util.ArrayList<>();
        for (ParameterMapping pm : bs.getParameterMappings()) {
            if (pm.getProperty().startsWith("__frch_")) {
                boundValues.add(String.valueOf(bs.getAdditionalParameter(pm.getProperty())));
            }
        }
        assertTrue(boundValues.contains(INJECTION),
                "注入载荷既没被拼进 SQL 也没进绑定参数（占位符可能被写死）: " + sql
                        + "，实际绑定值: " + boundValues);
    }

    @Test
    @DisplayName("绑定 SQL - 占位符数量应等于 哈希数 + 1（source）")
    void boundSql_placeholderCount_shouldMatch() {
        BoundSql bs = boundSql(List.of("h1", "h2", "h3"), "amap");
        long placeholders = bs.getSql().chars().filter(c -> c == '?').count();
        assertEquals(4, placeholders, "3 个哈希 + 1 个 source 应生成 4 个占位符，实际 SQL: " + bs.getSql());
    }

    @Test
    @DisplayName("绑定 SQL - 单元素列表 - 也应走预编译")
    void boundSql_singleHash_shouldBePrepared() {
        BoundSql bs = boundSql(List.of(INJECTION), "amap");
        String sql = bs.getSql();
        assertFalse(sql.contains("OR 1=1"), "单元素时也不能把载荷拼进 SQL: " + sql);
        assertEquals(2, sql.chars().filter(c -> c == '?').count(), "实际 SQL: " + sql);
    }

    @Test
    @DisplayName("绑定 SQL - 空列表 - 应退化成永假条件，不得生成语法非法的 IN ()")
    void boundSql_emptyList_shouldUseAlwaysFalse() {
        BoundSql bs = boundSql(List.of(), "amap");
        String sql = bs.getSql();
        assertFalse(sql.matches("(?s).*IN\\s*\\(\\s*\\).*"), "空列表生成了 IN () 语法错误: " + sql);
        assertTrue(sql.contains("1 = 0"), "空列表应退化成 1 = 0，实际: " + sql);
    }

    @Test
    @DisplayName("绑定 SQL - 哈希为 null - 应退化成永假条件，不得 NPE")
    void boundSql_nullList_shouldUseAlwaysFalse() {
        BoundSql bs = boundSql(null, "amap");
        String sql = bs.getSql();
        assertTrue(sql.contains("1 = 0"), "null 列表应退化成 1 = 0，实际: " + sql);
    }

    @Test
    @DisplayName("返回类型 - 批量查询应映射为 GeocodeCache")
    void statement_shouldMapToGeocodeCache() {
        assertEquals(GeocodeCache.class,
                statement.getResultMaps().get(0).getType(),
                "返回类型漂移会导致批量查询结果变成 Map 而静默丢字段");
    }
}
