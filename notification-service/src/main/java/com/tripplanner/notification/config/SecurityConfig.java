package com.tripplanner.notification.config;

import com.tripplanner.common.security.GatewayHeaderAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 安全配置 - Gateway 已验证 JWT，下游服务通过 Header 传递用户信息
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           @Value("${gateway.internal-token:}") String internalToken) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .addFilterBefore(new GatewayHeaderAuthFilter(internalToken), UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/**").permitAll()
                // ISSUE-031：/api/ws-test/** 是调试端点，其中 /broadcast 可向 /topic/system
                // 广播系统公告、/kickout 可踢掉用户全部会话。此前只要求“登录”，
                // 任何普通用户都能调用。收口到 ADMIN（控制器内部还有第二道闸）；
                // 生产环境另外用 ws.test.enabled=false 让整个控制器不注册。
                .requestMatchers("/api/ws-test/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            );
        return http.build();
    }
}
