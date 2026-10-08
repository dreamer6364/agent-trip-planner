package com.tripplanner.trip.config;

import com.tripplanner.common.security.GatewayHeaderAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 安全配置 - Gateway 已验证 JWT，下游服务通过 Header 传递用户信息
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           @Value("${gateway.internal-token:}") String internalToken) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .addFilterBefore(new GatewayHeaderAuthFilter(internalToken), UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/**").permitAll()
                .requestMatchers("/swagger-ui/**", "/v3/api-docs/**").permitAll()
                .requestMatchers("/api/internal/**").permitAll()
                .requestMatchers("/api/trips/public", "/api/trips/public/**").permitAll()
                .requestMatchers("/api/trips/shared/**").permitAll()
                .requestMatchers("/api/trips/covers").permitAll()
                .anyRequest().authenticated()
            );
        return http.build();
    }
}
