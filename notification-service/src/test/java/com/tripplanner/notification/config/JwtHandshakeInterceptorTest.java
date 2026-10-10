package com.tripplanner.notification.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.socket.WebSocketHandler;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JWT 握手拦截器 / STOMP 入站鉴权单元测试（ISSUE-003）
 *
 * <p>覆盖：伪造令牌（alg=none、异私钥签名、篡改 payload）、过期令牌、缺 exp、
 * 缺令牌的 fail-closed 行为，以及订阅目的地的越权拦截。
 * 纯 JUnit + Nimbus 本地密钥，不依赖 Spring 容器、数据库与 Docker。</p>
 */
class JwtHandshakeInterceptorTest {

    private static final String USER_ID = "user-real-001";
    private static final String VICTIM_ID = "user-victim-999";
    private static final String SESSION_ID = "sess-abc-123";

    /** ISSUE-025：握手令牌现在也校验 iss / aud，这里须与签发端口径一致 */
    private static final String ISSUER = "trip-planner";
    private static final String AUDIENCE = "trip-planner-api";

    private final KeyPair realKeyPair = generateKeyPair();
    private final KeyPair attackerKeyPair = generateKeyPair();

    private final NimbusJwtDecoder decoder = JwtConfig.createStrictDecoder(
            (RSAPublicKey) realKeyPair.getPublic(), ISSUER, AUDIENCE);

    /** ISSUE-026：默认返回"未吊销"，正例用例不受影响；吊销场景见 Revocation 嵌套类 */
    private final TokenRevocationChecker revocationChecker = mock(TokenRevocationChecker.class);

    private final JwtHandshakeInterceptor interceptor = new JwtHandshakeInterceptor(decoder, revocationChecker);

    // ==================== 握手阶段认证 ====================

    @Nested
    @DisplayName("握手阶段 JWT 验签")
    class HandshakeAuthentication {

        @Test
        @DisplayName("TC-01 正常令牌 - Query 参数方式应握手成功并绑定 userId")
        void handshake_validTokenInQuery_shouldBindUserId() throws Exception {
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID, Instant.now().plusSeconds(600), true);
            Map<String, Object> attributes = new HashMap<>();

            boolean result = interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes);

            assertTrue(result, "合法签名令牌应放行握手");
            assertEquals(USER_ID, attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
            assertFalse(attributes.containsKey("token"), "会话属性不得存放令牌本体");
        }

        @Test
        @DisplayName("TC-02 正常令牌 - Authorization 头方式应握手成功")
        void handshake_validTokenInHeader_shouldBindUserId() throws Exception {
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID, Instant.now().plusSeconds(600), true);

            ServerHttpRequest request = mock(ServerHttpRequest.class);
            when(request.getURI()).thenReturn(URI.create("/ws/notify"));
            HttpHeaders headers = new HttpHeaders();
            headers.set("Authorization", "Bearer " + token);
            when(request.getHeaders()).thenReturn(headers);

            Map<String, Object> attributes = new HashMap<>();
            assertTrue(interceptor.beforeHandshake(request, mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
            assertEquals(USER_ID, attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
        }

        @Test
        @DisplayName("TC-03 伪造令牌 alg=none 冒充受害者 - 必须拒绝")
        void handshake_unsignedToken_shouldReject() {
            Map<String, Object> attributes = new HashMap<>();
            ServerHttpResponse response = mock(ServerHttpResponse.class);

            boolean result = interceptor.beforeHandshake(requestWithToken(unsignedToken(VICTIM_ID)),
                    response, mock(WebSocketHandler.class), attributes);

            assertFalse(result, "无签名令牌不得放行（ISSUE-003 原始攻击路径）");
            assertNull(attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
            verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("TC-04 篡改 payload（真签名 + 换 sub 为受害者） - 必须拒绝")
        void handshake_tamperedPayload_shouldReject() throws Exception {
            String valid = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID, Instant.now().plusSeconds(600), true);
            String tampered = replaceSubjectKeepSignature(valid, VICTIM_ID);
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(tampered), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
            assertNull(attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
        }

        @Test
        @DisplayName("TC-05 攻击者自签令牌（持有自己的密钥）声称受害者 - 必须拒绝")
        void handshake_foreignSignedToken_shouldReject() throws Exception {
            String token = signedToken((RSAPrivateKey) attackerKeyPair.getPrivate(), VICTIM_ID,
                    Instant.now().plusSeconds(600), true);
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
        }

        @Test
        @DisplayName("TC-05b ISSUE-025：真密钥签名但签发者不符的令牌 - 必须拒绝（跨环境互认）")
        void handshake_foreignIssuerToken_shouldReject() throws Exception {
            String token = signedTokenWithIssuer((RSAPrivateKey) realKeyPair.getPrivate(), VICTIM_ID,
                    Instant.now().plusSeconds(600), true, "trip-planner-uat", AUDIENCE);
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes),
                    "uat 环境签发的令牌不得在生产环境的 WebSocket 握手中生效（ISSUE-025）");
            assertNull(attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
        }

        @Test
        @DisplayName("TC-05c ISSUE-025：受众不符的令牌 - 必须拒绝")
        void handshake_foreignAudienceToken_shouldReject() throws Exception {
            String token = signedTokenWithIssuer((RSAPrivateKey) realKeyPair.getPrivate(), VICTIM_ID,
                    Instant.now().plusSeconds(600), true, ISSUER, "some-other-api");
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
        }

        @Test
        @DisplayName("TC-06 过期令牌 - 必须拒绝")
        void handshake_expiredToken_shouldReject() throws Exception {
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID,
                    Instant.now().minusSeconds(3600), true);
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
        }

        @Test
        @DisplayName("TC-07 缺少 exp 声明的令牌 - 必须拒绝（fail-closed）")
        void handshake_missingExpToken_shouldReject() throws Exception {
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID, null, false);
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
        }

        @Test
        @DisplayName("TC-08 缺少令牌 / 畸形输入 - 必须拒绝且不抛异常")
        void handshake_missingOrBrokenToken_shouldReject() {
            Map<String, Object> attributes = new HashMap<>();

            assertFalse(interceptor.beforeHandshake(requestWithToken(null), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
            assertFalse(interceptor.beforeHandshake(requestWithToken(""), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
            assertFalse(interceptor.beforeHandshake(requestWithToken("a.b.c"), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
        }
    }

    // ==================== 吊销名单（ISSUE-026） ====================

    @Nested
    @DisplayName("登出后的令牌不得再建立 WebSocket 连接")
    class Revocation {

        @Test
        @DisplayName("ISSUE-026：已被吊销（登出/改密）的令牌必须拒绝握手")
        void handshake_revokedToken_shouldReject() throws Exception {
            when(revocationChecker.isRevoked(any(Jwt.class))).thenReturn(true);
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID,
                    Instant.now().plusSeconds(600), true);

            Map<String, Object> attributes = new HashMap<>();
            ServerHttpResponse response = mock(ServerHttpResponse.class);

            boolean result = interceptor.beforeHandshake(requestWithToken(token), response,
                    mock(WebSocketHandler.class), attributes);

            assertFalse(result, "登出之后 WS 通道同样必须断开 —— 否则 HTTP 封了、推送照发");
            assertNull(attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
            verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("未被吊销的令牌照常握手成功（不能把正常流量挡在门外）")
        void handshake_notRevoked_shouldPass() throws Exception {
            when(revocationChecker.isRevoked(any(Jwt.class))).thenReturn(false);
            String token = signedToken((RSAPrivateKey) realKeyPair.getPrivate(), USER_ID,
                    Instant.now().plusSeconds(600), true);

            Map<String, Object> attributes = new HashMap<>();

            assertTrue(interceptor.beforeHandshake(requestWithToken(token), mock(ServerHttpResponse.class),
                    mock(WebSocketHandler.class), attributes));
            assertEquals(USER_ID, attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
        }
    }

    // ==================== STOMP 订阅鉴权 ====================

    @Nested
    @DisplayName("STOMP 入站订阅鉴权")
    class SubscribeAuthorization {

        @Test
        @DisplayName("TC-09 已认证用户订阅 /user/queue/progress - 应放行且不改写消息头")
        void subscribe_ownPrivateQueue_shouldPass() {
            Message<byte[]> message = subscribeMessage("/user/queue/progress", SESSION_ID, sessionAttributes(USER_ID));

            Message<?> result = assertDoesNotThrow(() -> interceptor.preSend(message, mock(MessageChannel.class)));

            // 入站消息在拦截器处为 immutable，鉴权通过后必须原样透传（不得尝试 setUser）
            assertSame(message, result);
            // 会话身份仍以握手写入的会话属性为准，客户端无法通过 STOMP 帧覆盖
            assertNull(StompHeaderAccessor.wrap(result).getUser());
            assertEquals(USER_ID, StompHeaderAccessor.wrap(result)
                    .getSessionAttributes()
                    .get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID));
        }

        @Test
        @DisplayName("TC-10 未认证会话（无会话身份）订阅 - 必须拒绝")
        void subscribe_unauthenticated_shouldReject() {
            Message<byte[]> message = subscribeMessage("/user/queue/progress", SESSION_ID, new HashMap<>());

            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(message, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-11 直接订阅他人会话私有队列 /user/{otherSessionId}/queue/progress - 必须拒绝")
        void subscribe_otherSessionPrivateQueue_shouldReject() {
            Message<byte[]> message = subscribeMessage("/user/sess-victim-666/queue/progress", SESSION_ID,
                    sessionAttributes(USER_ID));

            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(message, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-12 订阅裸 /queue/progress（共享队列，非用户私有） - 必须拒绝")
        void subscribe_bareQueue_shouldReject() {
            Message<byte[]> message = subscribeMessage("/queue/progress", SESSION_ID, sessionAttributes(USER_ID));

            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(message, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-13 订阅任意业务 topic（如 /topic/tasks/{他人taskId}） - 必须拒绝")
        void subscribe_arbitraryTopic_shouldReject() {
            Message<byte[]> message = subscribeMessage("/topic/tasks/task-of-victim", SESSION_ID,
                    sessionAttributes(USER_ID));

            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(message, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-14 订阅公共广播频道 /topic/system - 应放行")
        void subscribe_publicTopic_shouldPass() {
            Message<byte[]> message = subscribeMessage("/topic/system", SESSION_ID, sessionAttributes(USER_ID));

            assertDoesNotThrow(() -> interceptor.preSend(message, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-15 CONNECT 无身份 / SEND 到服务端 - 必须拒绝")
        void connectAndSend_shouldEnforceAuth() {
            Message<byte[]> connect = buildMessage(StompCommand.CONNECT, null, SESSION_ID, new HashMap<>());
            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(connect, mock(MessageChannel.class)));

            Message<byte[]> send = buildMessage(StompCommand.SEND, "/app/anything", SESSION_ID,
                    sessionAttributes(USER_ID));
            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(send, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-17 入站消息为 immutable（生产真实形态）- 鉴权不得抛 Already immutable")
        void subscribe_immutableMessage_shouldStillWork() {
            // 不调用 setLeaveMutable：与 StompSubProtocolHandler 交付给拦截器链时的形态一致
            StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
            accessor.setDestination("/user/queue/progress");
            accessor.setSessionId(SESSION_ID);
            accessor.setSessionAttributes(sessionAttributes(USER_ID));
            Message<byte[]> allowed = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
            assertDoesNotThrow(() -> interceptor.preSend(allowed, mock(MessageChannel.class)));

            StompHeaderAccessor victimAccessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
            victimAccessor.setDestination("/user/sess-victim-666/queue/progress");
            victimAccessor.setSessionId(SESSION_ID);
            victimAccessor.setSessionAttributes(sessionAttributes(USER_ID));
            Message<byte[]> denied = MessageBuilder.createMessage(new byte[0], victimAccessor.getMessageHeaders());
            assertThrows(AccessDeniedException.class,
                    () -> interceptor.preSend(denied, mock(MessageChannel.class)));
        }

        @Test
        @DisplayName("TC-16 目的地白名单规则 - 逐条校验")
        void destinationRules_shouldMatchWhitelist() {
            assertTrue(JwtHandshakeInterceptor.isDestinationAllowed("/user/queue/progress", SESSION_ID));
            assertTrue(JwtHandshakeInterceptor.isDestinationAllowed("/user/topic/notifications", SESSION_ID));
            assertTrue(JwtHandshakeInterceptor.isDestinationAllowed("/user/" + SESSION_ID + "/queue/progress", SESSION_ID));
            assertTrue(JwtHandshakeInterceptor.isDestinationAllowed("/topic/system", SESSION_ID));

            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed("/user/other-session/queue/progress", SESSION_ID));
            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed("/queue/progress", SESSION_ID));
            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed("/topic/tasks/123", SESSION_ID));
            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed("/user", SESSION_ID));
            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed(null, SESSION_ID));
            assertFalse(JwtHandshakeInterceptor.isDestinationAllowed("/user/other-session/queue/progress", null));
        }
    }

    // ==================== 辅助方法 ====================

    private ServerHttpRequest requestWithToken(String token) {
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        String uri = org.springframework.util.StringUtils.hasText(token)
                ? "/ws/notify?token=" + token
                : "/ws/notify";
        when(request.getURI()).thenReturn(URI.create(uri));
        when(request.getHeaders()).thenReturn(new HttpHeaders());
        return request;
    }

    private Map<String, Object> sessionAttributes(String userId) {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID, userId);
        return attributes;
    }

    private Message<byte[]> subscribeMessage(String destination, String sessionId, Map<String, Object> attributes) {
        return buildMessage(StompCommand.SUBSCRIBE, destination, sessionId, attributes);
    }

    private Message<byte[]> buildMessage(StompCommand command, String destination, String sessionId,
                                         Map<String, Object> attributes) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        if (destination != null) {
            accessor.setDestination(destination);
        }
        accessor.setSessionId(sessionId);
        accessor.setSessionAttributes(attributes);
        // 保持 header 可变：真实环境下 StompSubProtocolHandler 交付给入站拦截器链的消息同样是可变的
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private String signedToken(RSAPrivateKey privateKey, String subject, Instant exp, boolean includeExp)
            throws Exception {
        return signedTokenWithIssuer(privateKey, subject, exp, includeExp, ISSUER, AUDIENCE);
    }

    private String signedTokenWithIssuer(RSAPrivateKey privateKey, String subject, Instant exp,
                                         boolean includeExp, String issuer, String audience) throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                // ISSUE-025：iss / aud 现在是接收端的强制要求，合法令牌必须带上
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .issueTime(Date.from(Instant.now()));
        if (includeExp && exp != null) {
            claims.expirationTime(Date.from(exp));
        }
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims.build());
        jwt.sign(new RSASSASigner(privateKey));
        return jwt.serialize();
    }

    /** alg=none 的无签名令牌（ISSUE-003 攻击方式） */
    private String unsignedToken(String subject) {
        String header = encodeBase64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}");
        String payload = encodeBase64Url("{\"sub\":\"" + subject + "\",\"exp\":"
                + Instant.now().plusSeconds(600).getEpochSecond() + "}");
        return header + "." + payload + ".";
    }

    /** 保留原签名，把 payload 的 sub 换成受害者 */
    private String replaceSubjectKeepSignature(String token, String victimId) {
        String[] parts = token.split("\\.");
        String tampered = encodeBase64Url("{\"sub\":\"" + victimId + "\",\"exp\":"
                + Instant.now().plusSeconds(600).getEpochSecond() + "}");
        return parts[0] + "." + tampered + "." + parts[2];
    }

    private String encodeBase64Url(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static KeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("测试密钥生成失败", e);
        }
    }
}
