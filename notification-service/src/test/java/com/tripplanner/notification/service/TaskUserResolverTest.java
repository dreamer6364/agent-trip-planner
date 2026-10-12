package com.tripplanner.notification.service;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class TaskUserResolverTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private TaskUserResolver resolver;

    @Test
    @DisplayName("记住的映射能反查回来（推送侧兜底闭环）")
    void remembersAndResolves() {
        given(stringRedisTemplate.opsForValue()).willReturn(valueOperations);
        resolver.remember("T1", "U1");
        verify(valueOperations).set(PlanningTaskKeys.taskUserKey("T1"), "U1",
                PlanningTaskKeys.TASK_USER_TTL_HOURS, TimeUnit.HOURS);

        given(valueOperations.get(PlanningTaskKeys.taskUserKey("T1"))).willReturn("U1");
        assertThat(resolver.resolve("T1")).isEqualTo("U1");
    }

    @Test
    @DisplayName("空白输入不写不查")
    void blankInputIsIgnored() {
        resolver.remember(null, "U1");
        resolver.remember("  ", "U1");
        resolver.remember("T1", null);

        verify(stringRedisTemplate, never()).opsForValue();
        assertThat(resolver.resolve(null)).isNull();
        assertThat(resolver.resolve("")).isNull();
    }

    @Test
    @DisplayName("Redis 抖动：读写失败都返回 null，不把异常抛给监听器")
    void redisFailureIsTolerated() {
        given(stringRedisTemplate.opsForValue()).willThrow(new IllegalStateException("Redis 不可用"));

        assertThat(resolver.resolve("T1")).isNull();
        resolver.remember("T1", "U1"); // 不得抛出
    }

    @Test
    @DisplayName("查到空白值按查不到处理")
    void blankStoredValueIsTreatedAsMissing() {
        given(stringRedisTemplate.opsForValue()).willReturn(valueOperations);
        given(valueOperations.get(anyString())).willReturn("   ");

        assertThat(resolver.resolve("T1")).isNull();
    }

    @Test
    @DisplayName("反查结果去空白")
    void trimsResolvedValue() {
        given(stringRedisTemplate.opsForValue()).willReturn(valueOperations);
        given(valueOperations.get(anyString())).willReturn(" U1 ");

        assertThat(resolver.resolve("T1")).isEqualTo("U1");
    }

    @Test
    @DisplayName("键名与 PlanningTaskKeys 一致：发布端与消费端共用同一份约定")
    void usesSharedKeyConvention() {
        given(stringRedisTemplate.opsForValue()).willReturn(valueOperations);

        resolver.remember("T1", "U1");

        verify(valueOperations).set(eq("planning:task:T1:userId"), any(), eq(2L), any(TimeUnit.class));
    }
}
