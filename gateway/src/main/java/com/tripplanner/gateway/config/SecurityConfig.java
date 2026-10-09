package com.tripplanner.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import reactor.core.publisher.Mono;

import java.security.interfaces.RSAPublicKey;

/**
 * 网关安全配置
 * - /api/** 和 /ws/** → JWT 验证
 * - 其他路径 → 完全开放 (SPA + 静态资源)
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    /** JWT 中承载角色的声明名（auth-service JwtTokenService 签发） */
    private static final String ROLES_CLAIM = "roles";

    @Value("${jwt.public-key:}")
    private String publicKeyPem;

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http, ReactiveJwtDecoder jwtDecoder) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)

                .authorizeExchange(exchanges -> exchanges
                        // 公开端点
                        .pathMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .pathMatchers("/api/auth/register", "/api/auth/login", "/api/auth/refresh").permitAll()
                        // 头像文件公开读取（<img> 直连加载，不携带 Authorization）
                        .pathMatchers(HttpMethod.GET, "/api/auth/avatars/**").permitAll()
                        .pathMatchers("/api/trips/public", "/api/trips/public/**").permitAll()
                        .pathMatchers("/api/trips/shared/**").permitAll()
                        .pathMatchers("/api/trips/covers").permitAll()
                        .pathMatchers("/api/agent/**").permitAll()
                        .pathMatchers("/shared/**").permitAll()
                        .pathMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        // 监控端点：仅健康检查保持匿名（start-all.ps1 与各服务的探活依赖它），
                        // 其余（含 /actuator/gateway/routes 读写拓扑、动态注入路由）一律要求 ADMIN
                        // —— ISSUE-004 之前 /actuator/** 整体 permitAll，可枚举内部拓扑并注入恶意路由
                        .pathMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                        .pathMatchers("/actuator/**").hasRole("ADMIN")

                        // API 路由需要认证 (除上面已放行的)
                        .pathMatchers("/api/**").authenticated()

                        // WebSocket 需要认证
                        .pathMatchers("/ws/**").authenticated()

                        // 所有其他路径 (SPA 路由、静态资源) 完全开放
                        .anyExchange().permitAll()
                )

                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .jwtDecoder(jwtDecoder)
                                // 默认转换器只认 scope/scp 声明，本项目权限在 roles 声明里，
                                // 不映射则 hasRole("ADMIN") 永远为 false（权限判断形同虚设）
                                .jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint((exchange, ex) -> {
                            var response = exchange.getResponse();
                            response.setStatusCode(HttpStatus.UNAUTHORIZED);
                            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                            return response.writeWith(Mono.just(
                                    response.bufferFactory().wrap(
                                            "{\"success\":false,\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"未授权访问\"}}".getBytes()
                                    )
                            ));
                        })
                )

                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .build();
    }

    /**
     * 把 JWT 的 {@code roles} 声明映射为 {@code ROLE_*} 权限（与下游服务 UserPrincipal 口径一致）。
     *
     * <p>Spring Security 默认的 {@link JwtGrantedAuthoritiesConverter} 只认 {@code scope} / {@code scp}
     * 声明且前缀为 {@code SCOPE_}，本项目的角色写在 {@code roles} 声明中；不配置这个转换器，
     * {@code hasRole("ADMIN")} 之类的判断会永远为 false。</p>
     */
    @Bean
    public ReactiveJwtAuthenticationConverterAdapter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authoritiesConverter = new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthoritiesClaimName(ROLES_CLAIM);
        authoritiesConverter.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);
        return new ReactiveJwtAuthenticationConverterAdapter(converter);
    }

    @Bean
    public ReactiveJwtDecoder jwtDecoder() {
        String publicKeyContent = resolvePublicKey();
        publicKeyContent = publicKeyContent
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");

        try {
            java.security.KeyFactory keyFactory = java.security.KeyFactory.getInstance("RSA");
            java.security.spec.X509EncodedKeySpec spec = new java.security.spec.X509EncodedKeySpec(
                    java.util.Base64.getDecoder().decode(publicKeyContent)
            );
            RSAPublicKey publicKey = (RSAPublicKey) keyFactory.generatePublic(spec);
            return NimbusReactiveJwtDecoder.withPublicKey(publicKey).build();
        } catch (Exception e) {
            throw new IllegalStateException("JWT 公钥加载失败", e);
        }
    }

    private String resolvePublicKey() {
        if (publicKeyPem != null && !publicKeyPem.isBlank() && !publicKeyPem.startsWith("classpath:")) {
            return publicKeyPem;
        }
        try (var is = new org.springframework.core.io.ClassPathResource("keys/public_key.pem").getInputStream()) {
            return new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("无法从 classpath 加载 JWT 公钥", e);
        }
    }
}
