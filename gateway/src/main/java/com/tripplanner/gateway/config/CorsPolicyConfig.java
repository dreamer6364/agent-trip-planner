package com.tripplanner.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * CORS 白名单策略（ISSUE-027）。
 *
 * <p>此前网关自己拼响应头：把请求里的 {@code Origin} 原样回写成
 * {@code Access-Control-Allow-Origin}，再配 {@code Allow-Credentials: true} 和
 * {@code Allow-Headers: *}。这等于对全网关闭同源策略 —— 任意站点用
 * {@code fetch(url, {credentials:'include'})} 就能以受害者身份读取本域响应，
 * {@code Allow-Headers: *} 还顺带放行了一切自定义头。同源策略拦不住的，
 * 网关自己替攻击者签了放行条。</p>
 *
 * <p>现在改用 Spring 官方 {@link CorsConfiguration}：Origin 必须命中白名单才回写，
 * 不命中则一个 CORS 头都不给（浏览器侧直接按跨域失败处理）；请求头收敛为前端
 * 真正会发的那几个，不再用 {@code *}（{@code *} 与 {@code Allow-Credentials: true}
 * 本身就是非法组合，浏览器同样会拒绝，配了只是给人虚假的安全感）。</p>
 *
 * <p>白名单留空 = 不允许任何跨域来源。前端 dev 走 vite proxy、生产由网关同源托管，
 * 本来都不依赖 CORS；真有其它域名要用，必须显式配置。</p>
 */
@Configuration
public class CorsPolicyConfig {

    /** 前端实际会带的请求头。不含内部身份头（网关 default-filters 一律剥离，不该由客户端声明） */
    static final List<String> ALLOWED_HEADERS = List.of(
            "Authorization",
            "Content-Type",
            "Accept",
            "X-Device-Id",
            "X-Refresh-Token",
            "X-Requested-With",
            // ISSUE-034：分享密码走这个头而不是 URL（不进浏览器历史 / 网关访问日志）。
            // 一旦前端被配成跨域部署，自定义头会触发预检，没在允许列表里就会被浏览器拦下，
            // 而服务端完全无感 —— 属于"同源能跑、跨域静默失败"的那类坑。
            "X-Share-Password"
    );

    static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    /** 预检结果缓存时长（秒） */
    static final long MAX_AGE = 3600L;

    /** 逗号分隔的精确 Origin 列表，例如 {@code https://app.example.com,https://admin.example.com} */
    @Value("${gateway.cors.allowed-origins:}")
    private String allowedOrigins;

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        // 空列表 = 不放行任何跨域来源；CorsConfiguration 对未命中来源直接拒绝
        config.setAllowedOrigins(parseOrigins(allowedOrigins));
        config.setAllowedMethods(ALLOWED_METHODS);
        config.setAllowedHeaders(ALLOWED_HEADERS);
        config.setAllowCredentials(true);
        config.setMaxAge(MAX_AGE);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    /**
     * 解析白名单；出现 {@code *} 直接启动失败。
     *
     * <p>{@code *} 与 {@code Allow-Credentials: true} 在浏览器侧是非法组合，
     * 但服务端配上之后日志里一切正常、单测也照样"通过"，是最容易埋进去的假修复。
     * 与其让它悄悄退化成"放行一切"，不如在装配期就炸出来。</p>
     */
    static List<String> parseOrigins(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> origins = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                // Origin 结尾的斜杠没有语义，统一剥掉，避免白名单写 http://a.com/
                // 而浏览器发 http://a.com 时被判为不匹配
                .map(CorsPolicyConfig::stripTrailingSlash)
                .toList();
        if (origins.contains("*")) {
            throw new IllegalStateException(
                    "gateway.cors.allowed-origins 不允许使用通配符 '*'（与 Allow-Credentials:true 冲突，"
                            + "浏览器会直接拒绝且服务端无法察觉）。请列出精确的 Origin。");
        }
        return origins;
    }

    private static String stripTrailingSlash(String origin) {
        return origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
    }
}
