package com.tripplanner.plan.controller;

import com.tripplanner.plan.agent.clarify.PoiClarifyService;
import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.response.ClarifyResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-059 / v1.39.0 守卫：{@code /api/agent/clarify} 端点的存在性与契约。
 *
 * <p>这里**全部走反射**，不直接引用 {@code AgentController#clarify} 这个方法。
 * 原因：反向验证时要 {@code git checkout HEAD -- AgentController.java} 把端点撤掉，
 * 若守卫直接引用该方法，还原后会变成**编译失败**，一条红项都列不出来 ——
 * 那等于没验证。反射写法在端点消失后仍能编译，并如实报红。
 */
@DisplayName("模糊需求澄清 · 端点契约")
class ClarifyEndpointContractTest {

    @Test
    @DisplayName("TC-01 AgentController 上挂着 POST /api/agent/clarify")
    void clarifyEndpointExists() {
        Method m = findClarifyMethod();
        assertThat(m)
                .as("AgentController 缺少 POST /clarify 端点")
                .isNotNull();
        assertThat(m.getAnnotation(PostMapping.class).value())
                .containsExactly("/clarify");
    }

    @Test
    @DisplayName("TC-02 端点落在 /api/agent 前缀下（网关按 /api/agent/** 路由到本服务）")
    void controllerIsMappedUnderAgentPath() {
        RequestMapping mapping = AgentController.class.getAnnotation(RequestMapping.class);
        assertThat(mapping).isNotNull();
        assertThat(mapping.value()).containsExactly("/api/agent");
    }

    @Test
    @DisplayName("TC-03 请求体是 ClarifyRequest 且带 @Valid（脏输入要在入口被拦，不能带进 LLM）")
    void bodyIsValidatedClarifyRequest() {
        Method m = findClarifyMethod();
        assertThat(m).isNotNull();
        assertThat(m.getParameterTypes()).containsExactly(ClarifyRequest.class);

        Parameter p = m.getParameters()[0];
        assertThat(p.getAnnotation(RequestBody.class)).isNotNull();
        assertThat(p.getAnnotation(jakarta.validation.Valid.class)).isNotNull();
    }

    @Test
    @DisplayName("TC-04 返回类型是 ApiResponse<ClarifyResponse>（前端按 data 取值，不能是裸 Map）")
    void returnsTypedEnvelope() {
        Method m = findClarifyMethod();
        assertThat(m).isNotNull();
        assertThat(m.getGenericReturnType().getTypeName())
                .contains("ApiResponse")
                .contains("ClarifyResponse");
    }

    @Test
    @DisplayName("TC-05 控制器依赖了 PoiClarifyService（接口不是摆设，真的接了实现）")
    void controllerDependsOnClarifyService() {
        boolean hasField = Arrays.stream(AgentController.class.getDeclaredFields())
                .anyMatch(f -> f.getType() == PoiClarifyService.class);
        boolean hasCtorParam = Arrays.stream(AgentController.class.getDeclaredConstructors())
                .anyMatch(c -> Arrays.asList(c.getParameterTypes()).contains(PoiClarifyService.class));

        assertThat(hasField)
                .as("AgentController 未注入 PoiClarifyService —— 端点会 NPE")
                .isTrue();
        assertThat(hasCtorParam).isTrue();
    }

    private static Method findClarifyMethod() {
        for (Method m : AgentController.class.getDeclaredMethods()) {
            PostMapping post = m.getAnnotation(PostMapping.class);
            if (post != null && Arrays.asList(post.value()).contains("/clarify")) {
                return m;
            }
        }
        return null;
    }
}
