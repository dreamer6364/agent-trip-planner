package com.tripplanner.plan.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.plan.entity.PlanTask;
import com.tripplanner.plan.repository.PlanTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-013：planning_tasks 缺 updated_at / retry_count / version 三列
 *
 * <p>实体声明了这三个字段（updated_at 还是 FieldFill.INSERT_UPDATE，version 带 @Version），
 * 而建表脚本里一列都没有 —— MetaObjectHandler 写 updated_at 时直接 Unknown column，
 * 5 处 updateById 全炸，任务进度推不动、重试与死信逻辑失效。
 * 这里守住 Java 侧：建表列补上之后，实体必须给出确定的初值，不能插入 NULL。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanTaskSchemaFieldsTest {

    @Mock
    private PlanTaskRepository taskRepository;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    private PlanTaskService taskService;

    @BeforeEach
    void setUp() {
        taskService = new PlanTaskService(taskRepository, new JsonUtils(new ObjectMapper()), redisTemplate);
    }

    @Test
    @DisplayName("createTask 必须给 version 与 retry_count 初值，否则插入 NULL 会让乐观锁与重试判断失效")
    void createTaskShouldInitializeVersionAndRetryCount() {
        taskService.createTask("trip-1", "version-1", "plan", Map.of("city", "北京"));

        ArgumentCaptor<PlanTask> captor = ArgumentCaptor.forClass(PlanTask.class);
        verify(taskRepository).insert(captor.capture());
        PlanTask inserted = captor.getValue();

        assertThat(inserted.getVersion()).isEqualTo(0L);
        assertThat(inserted.getRetryCount()).isEqualTo(0);
        assertThat(inserted.getStatus()).isEqualTo("pending");
    }

    @Test
    @DisplayName("retry_count 为 NULL（补列前的存量行）时自增不得 NPE")
    void incrementRetryShouldTolerateNullRetryCount() {
        PlanTask legacy = new PlanTask();
        legacy.setId("task-legacy");
        legacy.setRetryCount(null);
        given(taskRepository.selectById("task-legacy")).willReturn(legacy);

        taskService.incrementRetryAndReset("task-legacy");

        assertThat(legacy.getRetryCount()).isEqualTo(1);
        assertThat(legacy.getStatus()).isEqualTo("pending");
        verify(taskRepository).updateById(legacy);
    }

    @Test
    @DisplayName("重试达到上限（>=3）转 dead_letter，不再回到 pending")
    void incrementRetryShouldMoveToDeadLetterAtLimit() {
        PlanTask task = new PlanTask();
        task.setId("task-2");
        task.setRetryCount(2);
        given(taskRepository.selectById("task-2")).willReturn(task);

        taskService.incrementRetryAndReset("task-2");

        assertThat(task.getStatus()).isEqualTo("dead_letter");
        assertThat(task.getErrorMessage()).contains("超过最大重试次数");
        verify(taskRepository).updateById(task);
    }

    @Test
    @DisplayName("重试未达上限时重置为 pending 并清空错误")
    void incrementRetryShouldResetToPendingBelowLimit() {
        PlanTask task = new PlanTask();
        task.setId("task-3");
        task.setRetryCount(1);
        task.setProgress(60);
        task.setErrorMessage("上一次失败原因");
        given(taskRepository.selectById("task-3")).willReturn(task);

        taskService.incrementRetryAndReset("task-3");

        assertThat(task.getRetryCount()).isEqualTo(2);
        assertThat(task.getStatus()).isEqualTo("pending");
        assertThat(task.getProgress()).isZero();
        assertThat(task.getErrorMessage()).isNull();
    }
}
