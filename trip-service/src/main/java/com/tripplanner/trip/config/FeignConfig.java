package com.tripplanner.trip.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Request;
import feign.Retryer;
import feign.codec.Encoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Feign 客户端配置
 *
 * <p>ISSUE-023（1.38.23）：读超时从 300s 收敛到 60s。
 * 同步行程规划链路里，调用方会一直阻塞到 Feign 超时为止；
 * 300s 意味着一个"卡死"的 LLM 调用能把请求线程（以及当时被类级
 * {@code @Transactional} 持有的数据库连接）占用整整 5 分钟。
 * 超时可通过 {@code trip.feign.connect-timeout-ms} / {@code trip.feign.read-timeout-ms}
 * 覆盖，默认值在字段初始化里，保证脱离 Spring 容器单测时也有安全值。</p>
 */
@Configuration
public class FeignConfig {

    @Value("${trip.feign.connect-timeout-ms:10000}")
    private long connectTimeoutMs = 10_000L;

    @Value("${trip.feign.read-timeout-ms:60000}")
    private long readTimeoutMs = 60_000L;

    @Bean
    public Request.Options requestOptions() {
        return new Request.Options(
                connectTimeoutMs, TimeUnit.MILLISECONDS,
                readTimeoutMs, TimeUnit.MILLISECONDS,
                true
        );
    }

    @Bean
    public Retryer feignRetryer() {
        return Retryer.NEVER_RETRY;
    }

    @Bean
    public Encoder utf8JsonEncoder(ObjectMapper objectMapper) {
        return new Encoder() {
            @Override
            public void encode(Object object, Type bodyType, feign.RequestTemplate template)
                    throws feign.codec.EncodeException {
                try {
                    byte[] bytes = objectMapper.writeValueAsBytes(object);
                    template.body(bytes, StandardCharsets.UTF_8);
                    template.header("Content-Type",
                            MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
                } catch (Exception e) {
                    throw new feign.codec.EncodeException(e.getMessage(), e);
                }
            }
        };
    }
}
