package com.tripplanner.plan.agent.edit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一句话多意图的解析守卫（v1.60.0）。
 *
 * <p>用户原句「第二天太赶了，把故宫删了，再加个咖啡馆」拆成三个动作。
 * 以前的解析只产出一个 intent，后两句被静默丢掉 —— 用户以为说了就改了。
 */
class MultiIntentParserTest {

    private IntentParserService service;

    @BeforeEach
    void setUp() {
        service = new IntentParserService();
        ReflectionTestUtils.setField(service, "apiKey", "");
        ReflectionTestUtils.setField(service, "model", "glm-4.5-flash");
        ReflectionTestUtils.setField(service, "baseUrl", "https://open.bigmodel.cn/api/paas/v4");
        ReflectionTestUtils.setField(service, "timeoutSeconds", 30);
        ReflectionTestUtils.setField(service, "temperature", 0.1);
        ReflectionTestUtils.setField(service, "maxTokens", 1024);
    }

    @Test
    @DisplayName("TC-01 原句拆出诊断/删除/添加三个意图，顺序与用户说的一致")
    void threeIntentsInOneSentence() {
        EditIntent out = service.parseMulti(request("第二天太赶了，把故宫删了，再加个咖啡馆"));

        assertNotNull(out.getIntents(), "三个动作必须都留给落地侧");
        assertEquals(3, out.getIntents().size());
        assertEquals(List.of("diagnose", "remove", "add"),
                out.getIntents().stream().map(EditIntent::getAction).toList());
        assertEquals(2, out.getIntents().get(0).getDay(), "诊断要认出第二天");
        assertEquals("故宫", out.getIntents().get(1).getTargetName());
        EditIntent add = out.getIntents().get(2);
        assertEquals("咖啡馆", add.getNewName());
        assertTrue(add.isNeedChoice(), "泛指词仍要走候选，不能凭空落一个假地点");
        assertEquals("第二天太赶了，把故宫删了，再加个咖啡馆", add.getPlaceQuery(),
                "推荐查询用整句话，信息量最大");
        assertEquals("diagnose", out.getAction(), "顶层仍镜像第一个意图，老客户端照旧可读");
    }

    @Test
    @DisplayName("TC-02 单意图不产生 intents 字段，保持既有响应形状")
    void singleIntentKeepsOldShape() {
        EditIntent out = service.parseMulti(request("加个咖啡馆"));

        assertEquals("add", out.getAction());
        assertNull(out.getIntents(), "单意图不该凭空多一个数组字段");
    }

    @Test
    @DisplayName("TC-03 寒暄小句不算一个意图，不会把整句话误拆")
    void greetingClauseDoesNotCount() {
        EditIntent out = service.parseMulti(request("你好，把故宫删了"));

        assertNull(out.getIntents());
        assertEquals("remove", out.getAction());
        assertEquals("故宫", out.getTargetName());
    }

    @Test
    @DisplayName("TC-04 顿号不是分句标志：不能因为误切顿号就多出一个动作")
    void enumerationNotSplit() {
        EditIntent out = service.parseMulti(request("把故宫删了、加个天坛"));

        assertNull(out.getIntents(), "顿号不是分句标志；误切会把一句话拆成两次落地");
        assertEquals("remove", out.getAction());
    }

    @Test
    @DisplayName("TC-05 两个真动作按说的顺序保留，真地名不弹候选")
    void twoActionsKeepOrder() {
        EditIntent out = service.parseMulti(request("把故宫删了，再加个天坛"));

        assertNotNull(out.getIntents());
        assertEquals(List.of("remove", "add"),
                out.getIntents().stream().map(EditIntent::getAction).toList());
        assertEquals("天坛", out.getIntents().get(1).getNewName());
        assertFalse(out.getIntents().get(1).isNeedChoice());
    }

    @Test
    @DisplayName("TC-06 多意图响应可序列化：顶层不能是 intents 列表里的同一对象（自引用会栈溢出）")
    void multiIntentResponseSerializes() throws Exception {
        EditIntent out = service.parseMulti(request("第二天太赶了，把故宫删了，再加个咖啡馆"));

        String json = new ObjectMapper().writeValueAsString(out);
        assertTrue(json.contains("\"intents\""), "多意图结果要真的带出 intents: " + json);
        assertFalse(out == out.getIntents().get(0), "顶层必须是副本，不能自引用");
    }

    private static EditIntentRequest request(String rawInput) {
        EditIntentRequest r = new EditIntentRequest();
        r.setRawInput(rawInput);
        r.setCity("北京");
        r.setActivities(List.of(
                Map.of("name", "故宫", "day", 2),
                Map.of("name", "恭王府", "day", 3)));
        r.setRound(1);
        return r;
    }
}
