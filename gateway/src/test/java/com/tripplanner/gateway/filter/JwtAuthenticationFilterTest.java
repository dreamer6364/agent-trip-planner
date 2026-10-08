package com.tripplanner.gateway.filter;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JwtAuthenticationFilter} 单元测试（ISSUE-001）
 *
 * 覆盖：客户端伪造身份头剥离 / 验签后注入 / 无效签名不注入 / 匿名放行
 *
 * @author TripForge Team
 * @since 1.38.1
 */
class JwtAuthenticationFilterTest {

    private static final String SUB = "8a7f1c2e-0000-0000-0000-000000000001";

    private ReactiveJwtDecoder decoder;
    private RSAPrivateKey validPrivateKey;
    private RSAPrivateKey attackerPrivateKey;
    private final AtomicReference<ServerHttpRequest> forwarded = new AtomicReference<>();
    private final GatewayFilterChain chain = exchange -> {
        forwarded.set(exchange.getRequest());
        return Mono.empty();
    };

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair validKeyPair = generator.generateKeyPair();
        KeyPair attackerKeyPair = generator.generateKeyPair();
        validPrivateKey = (RSAPrivateKey) validKeyPair.getPrivate();
        attackerPrivateKey = (RSAPrivateKey) attackerKeyPair.getPrivate();
        decoder = NimbusReactiveJwtDecoder.withPublicKey((RSAPublicKey) validKeyPair.getPublic()).build();
        forwarded.set(null);
    }

    private String sign(RSAPrivateKey privateKey) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(SUB)
                .claim("email", "alice@example.com")
                .claim("name", "Alice")
                .claim("roles", List.of("USER", "ADMIN"))
                .issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 5 * 60_000L))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner(privateKey));
        return jwt.serialize();
    }

    private ServerHttpRequest filter(MockServerWebExchange exchange) {
        new JwtAuthenticationFilter(decoder).filter(exchange, chain).block();
        return forwarded.get();
    }

    @Test
    @DisplayName("过滤器 - 客户端伪造身份头且无令牌 - 身份头与内部令牌头全部被剥离")
    void filter_客户端伪造身份头无令牌_应被全部剥离() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/agent/stream")
                        .header("X-User-Id", "forged-user")
                        .header("X-User-Roles", "ADMIN")
                        .header("X-User-Email", "forged@example.com")
                        .header("X-User-Name", "Forged")
                        .header("X-Internal-Token", "forged-token"));

        ServerHttpRequest request = filter(exchange);

        assertThat(request).isNotNull();
        assertThat(request.getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Roles")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Email")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Name")).isNull();
        assertThat(request.getHeaders().getFirst("X-Internal-Token")).isNull();
    }

    @Test
    @DisplayName("过滤器 - 请求无 Authorization - 不注入身份头且透传 X-Request-Id")
    void filter_无Authorization_不注入身份头且透传RequestId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/trips/public")
                        .header("X-Request-Id", "req-abc-123"));

        ServerHttpRequest request = filter(exchange);

        assertThat(request).isNotNull();
        assertThat(request.getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Roles")).isNull();
        assertThat(request.getHeaders().getFirst("X-Request-Id")).isEqualTo("req-abc-123");
    }

    @Test
    @DisplayName("过滤器 - 无效签名的 JWT - 不注入任何身份头")
    void filter_无效签名JWT_不注入任何身份头() throws Exception {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/agent/stream")
                        .header("X-User-Id", "forged-user")
                        .header("Authorization", "Bearer " + sign(attackerPrivateKey)));

        ServerHttpRequest request = filter(exchange);

        assertThat(request).isNotNull();
        assertThat(request.getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Roles")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Email")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Name")).isNull();
    }

    @Test
    @DisplayName("过滤器 - 有效签名的 JWT - 注入验签后的身份头并覆盖伪造值")
    void filter_有效签名JWT_注入验签后的身份头() throws Exception {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/trips")
                        .header("X-User-Id", "forged-user")
                        .header("X-User-Roles", "ADMIN")
                        .header("X-Internal-Token", "forged-token")
                        .header("Authorization", "Bearer " + sign(validPrivateKey)));

        ServerHttpRequest request = filter(exchange);

        assertThat(request).isNotNull();
        assertThat(request.getHeaders().getFirst("X-User-Id")).isEqualTo(SUB);
        assertThat(request.getHeaders().getFirst("X-User-Email")).isEqualTo("alice@example.com");
        assertThat(request.getHeaders().getFirst("X-User-Name")).isEqualTo("Alice");
        assertThat(request.getHeaders().getFirst("X-User-Roles")).isEqualTo("USER,ADMIN");
        assertThat(request.getHeaders().getFirst("X-Internal-Token")).isNull();
        assertThat(request.getHeaders().getFirst("Authorization")).isNotBlank();
    }

    @Test
    @DisplayName("过滤器 - 非 Bearer 的 Authorization - 按匿名处理且剥离伪造身份头")
    void filter_非BearerAuthorization_按匿名处理() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/trips/public")
                        .header("X-User-Id", "forged-user")
                        .header("Authorization", "Basic dXNlcjpwYXNz"));

        ServerHttpRequest request = filter(exchange);

        assertThat(request).isNotNull();
        assertThat(request.getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(request.getHeaders().getFirst("X-User-Roles")).isNull();
    }
}
