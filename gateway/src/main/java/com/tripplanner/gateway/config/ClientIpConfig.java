package com.tripplanner.gateway.config;

import com.tripplanner.gateway.util.ClientIpResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;

/**
 * 客户端 IP 解析器的配置入口（ISSUE-056）。
 *
 * <p>默认只信任<b>回环地址</b>：本机调试与容器内端口转发（Nginx/K8s 在本机侧）
 * 的常见形态都能正常工作，而一旦有人直连网关伪造 {@code X-Forwarded-For}，直接无效。
 * 部署在前置反向代理 / 负载均衡之后时，必须显式把那一跳的地址配进
 * {@code gateway.client-ip.trusted-proxies}（或环境变量 {@code TRUSTED_PROXIES}），
 * 否则所有来源 IP 都会记成代理自己的地址 —— 宁可视野变小，也不让客户端自己说了算。</p>
 */
@Configuration
public class ClientIpConfig {

    @Bean
    public ClientIpResolver clientIpResolver(
            @Value("${gateway.client-ip.trusted-proxies:127.0.0.1/32,::1/128}") String trustedProxies,
            @Value("${gateway.client-ip.max-trust-depth:2}") int maxTrustDepth,
            @Value("${gateway.client-ip.trust-forwarded-headers:true}") boolean trustForwardedHeaders) {

        List<String> cidrs = Arrays.stream(trustedProxies.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();

        return ClientIpResolver.builder()
                .trustedProxies(cidrs)
                .maxTrustDepth(maxTrustDepth)
                .trustForwardedHeaders(trustForwardedHeaders)
                .build();
    }
}
