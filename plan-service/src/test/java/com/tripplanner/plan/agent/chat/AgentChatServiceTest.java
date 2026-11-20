package com.tripplanner.plan.agent.chat;

import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.tool.AgentToolExecutor;
import com.tripplanner.plan.agent.tool.AgentToolRegistry;
import com.tripplanner.plan.dto.request.ChatRequest;
import com.tripplanner.plan.dto.request.ChatTurn;
import com.tripplanner.plan.dto.response.ChatReply;
import com.tripplanner.plan.service.PlaceRecommendService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对话助手守卫（v1.44.0 功能 3）。
 *
 * <h3>这里守什么</h3>
 * <ul>
 *   <li><b>兜底必须接得住</b>：本机 LLM 不稳定是已知事实，LLM 不在时对话不能死 ——
 *       寒暄有人应、有候选让点、没候选请用户报名字，没有一种是"我没听懂"。</li>
 *   <li><b>推荐必须挂真实候选</b>：回复说"推荐博物馆"却给不出候选，就是把用户
 *       推进 2A 修过的那个坑（需求被当假地名）。</li>
 *   <li><b>非推荐轮不拉候选</b>：「故宫怎么样」也去检索一遍纯属浪费，
 *       而且会把不相关的卡片塞进回复。</li>
 *   <li><b>上下文必须进提示词</b>：行程、候选、用户原话不进提示词，
 *       LLM 只能瞎编 —— 这是"助手不像这个行程的助手"的根因。</li>
 * </ul>
 */
class AgentChatServiceTest {

    private PlaceRecommendService recommendService;
    private AmapMcpService amapMcpService;
    private AgentToolExecutor toolExecutor;
    private AgentChatService service;

    /** 记录最后一次生成的提示词，供"上下文进没进提示词"断言 */
    private String lastPrompt;

    @BeforeEach
    void setUp() {
        recommendService = mock(PlaceRecommendService.class);
        amapMcpService = mock(AmapMcpService.class);
        toolExecutor = new AgentToolExecutor(
                new AgentToolRegistry(List.of(), amapMcpService));
        // 子类替换掉真实 LLM 调用：apiKey 置空后 callLlm 直接返回 null（走兜底），
        // 需要 "LLM 正常" 的用例改覆写这个方法
        service = new AgentChatService(recommendService, toolExecutor) {
            @Override
            String callLlm(ChatRequest request, List<Map<String, Object>> candidates, String notice,
                           String toolContext) {
                lastPrompt = buildPrompt(request, candidates, notice, toolContext);
                return "国博挺值得一去的，藏品多、人也多，建议赶早。";
            }
        };
        ReflectionTestUtils.setField(service, "apiKey", "");
        ReflectionTestUtils.setField(service, "model", "glm-4.5-flash");
        ReflectionTestUtils.setField(service, "baseUrl", "https://open.bigmodel.cn/api/paas/v4");
        ReflectionTestUtils.setField(service, "timeoutSeconds", 30);
        ReflectionTestUtils.setField(service, "temperature", 0.7);
        ReflectionTestUtils.setField(service, "maxTokens", 512);
    }

    /** 换成一个"LLM 不可用"的服务（callLlm 恒 null），用于验证兜底 */
    private void withoutLlm() {
        toolExecutor = new AgentToolExecutor(
                new AgentToolRegistry(List.of(), amapMcpService));
        service = new AgentChatService(recommendService, toolExecutor) {
            @Override
            String callLlm(ChatRequest request, List<Map<String, Object>> candidates, String notice,
                           String toolContext) {
                lastPrompt = buildPrompt(request, candidates, notice, toolContext);
                return null; // 模拟超时/限流/没配 key
            }
        };
        ReflectionTestUtils.setField(service, "apiKey", "");
        ReflectionTestUtils.setField(service, "model", "glm-4.5-flash");
        ReflectionTestUtils.setField(service, "baseUrl", "https://open.bigmodel.cn/api/paas/v4");
        ReflectionTestUtils.setField(service, "timeoutSeconds", 30);
        ReflectionTestUtils.setField(service, "temperature", 0.7);
        ReflectionTestUtils.setField(service, "maxTokens", 512);
    }

    private static ChatRequest request(String message) {
        ChatRequest req = new ChatRequest();
        req.setMessage(message);
        req.setCity("北京");
        req.setActivities(activities());
        return req;
    }

    private static List<Map<String, Object>> activities() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("故宫", 1));
        acts.add(act("颐和园", 1));
        acts.add(act("天坛", 2));
        return acts;
    }

    private static Map<String, Object> act(String name, int day) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("poi_name", name);
        one.put("day", day);
        return one;
    }

    private static Map<String, Object> recommendResult(List<Map<String, Object>> candidates,
                                                       String source, String notice) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("candidates", candidates);
        out.put("source", source);
        out.put("notice", notice);
        return out;
    }

    private static List<Map<String, Object>> candidates(String... names) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String n : names) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", n);
            one.put("type", "博物馆");
            list.add(one);
        }
        return list;
    }

    @Test
    @DisplayName("TC-01 LLM 不可用 + 寒暄：兜底文案介绍能力，不当没听懂")
    void greetingFallsBackToCapabilityIntro() {
        withoutLlm();

        ChatReply reply = service.chat(request("你好"));

        assertTrue(reply.isFallback(), "LLM 不在必须如实标记");
        assertTrue(reply.getReply().contains("行程助手"), "寒暄兜底要介绍自己: " + reply.getReply());
        assertTrue(reply.getReply().contains("把故宫换成颐和园"), "要给出能做什么的例子: " + reply.getReply());
        assertTrue(reply.getCandidates().isEmpty(), "寒暄不该拉候选");
        verify(recommendService, never()).recommend(any());
    }

    @Test
    @DisplayName("TC-02 求推荐：候选必须挂上，回复用 LLM 生成")
    void recommendationAttachesCandidates() {
        when(recommendService.recommend(any()))
                .thenReturn(recommendResult(candidates("中国国家博物馆", "首都博物馆"), "amap", null));

        ChatReply reply = service.chat(request("给我推荐一个博物馆"));

        assertEquals("amap", reply.getCandidateSource());
        assertEquals(2, reply.getCandidates().size(), "候选要原样带给前端渲染卡片");
        assertEquals("中国国家博物馆", reply.getCandidates().get(0).get("name"));
        assertFalse(reply.isFallback(), "LLM 正常时不是兜底");
        assertTrue(reply.getReply().contains("国博"), "回复应是 LLM 生成的那个: " + reply.getReply());
        verify(recommendService).recommend(any());
    }

    @Test
    @DisplayName("TC-03 求推荐但 LLM 不可用：兜底文案让用户点卡片")
    void recommendationWithoutLlmStillGuidesToCards() {
        withoutLlm();
        when(recommendService.recommend(any()))
                .thenReturn(recommendResult(candidates("中国国家博物馆"), "amap", null));

        ChatReply reply = service.chat(request("给我推荐一个博物馆"));

        assertTrue(reply.isFallback());
        assertTrue(reply.getReply().contains("点一个"), "有候选就该让用户点: " + reply.getReply());
        assertEquals(1, reply.getCandidates().size());
    }

    @Test
    @DisplayName("TC-04 求推荐但检索为空：如实说没找到，并请用户直接报名字")
    void recommendationWithoutCandidatesSaysSo() {
        withoutLlm();
        when(recommendService.recommend(any())).thenReturn(recommendResult(List.of(), null, null));

        ChatReply reply = service.chat(request("给我推荐一个博物馆"));

        assertTrue(reply.isFallback());
        assertTrue(reply.getReply().contains("没检索到"), "没找到要如实说: " + reply.getReply());
        assertTrue(reply.getReply().contains("博物馆"), "要提到用户要的类别: " + reply.getReply());
        assertTrue(reply.getReply().contains("直接告诉我名字"), "要给可操作的下一步: " + reply.getReply());
        assertTrue(reply.getCandidates().isEmpty());
    }

    @Test
    @DisplayName("TC-05 候选是兜底来的：notice 必须进提示词，不能把天坛说成咖啡馆")
    void fallbackNoticeReachesPrompt() {
        when(recommendService.recommend(any())).thenReturn(recommendResult(
                candidates("天坛"), "amap", "没找到正好对得上的，先给你这些当地去处"));

        service.chat(request("给我推荐一个咖啡馆"));

        assertTrue(lastPrompt.contains("没找到正好对得上的"), "兜底原因必须进提示词: " + lastPrompt);
        assertTrue(lastPrompt.contains("如实提到"), "要要求模型如实说明: " + lastPrompt);
    }

    @Test
    @DisplayName("TC-06 非推荐轮不拉候选（无关卡片是纯打扰）")
    void plainChatDoesNotFetchCandidates() {
        ChatReply reply = service.chat(request("故宫怎么样"));

        verify(recommendService, never()).recommend(any());
        assertTrue(reply.getCandidates().isEmpty());
        assertFalse(reply.isFallback());
    }

    @Test
    @DisplayName("TC-07 提示词必须带上行程、历史与用户原话（否则 LLM 只能瞎编）")
    void promptCarriesContext() {
        ChatRequest req = request("第一天怎么样");
        ChatTurn turn = new ChatTurn();
        turn.setRole("user");
        turn.setContent("你好");
        req.setHistory(List.of(turn));

        service.chat(req);

        assertTrue(lastPrompt.contains("北京"), "城市要进提示词");
        assertTrue(lastPrompt.contains("第 1 天：故宫 → 颐和园"), "行程要进提示词: " + lastPrompt);
        assertTrue(lastPrompt.contains("第 2 天：天坛"), "第二天的安排也要进");
        assertTrue(lastPrompt.contains("第一天怎么样"), "用户原话要进提示词");
        assertTrue(lastPrompt.contains("你好"), "最近对话要进提示词");
    }

    @Test
    @DisplayName("TC-07b 已落地记忆要进提示词，并明确只作上下文不重复执行")
    void promptCarriesMemories() {
        ChatRequest req = request("还记得我改过什么吗");
        req.setMemories(List.of("把故宫换成了颐和园"));

        service.chat(req);

        assertTrue(lastPrompt.contains("已记住的历史改动"), "记忆段要进提示词: " + lastPrompt);
        assertTrue(lastPrompt.contains("把故宫换成了颐和园"), "记忆内容要进提示词");
        assertTrue(lastPrompt.contains("不要重复执行"), "要防止 LLM 把记忆当新指令");
    }

    @Test
    @DisplayName("TC-08 推荐服务炸了不影响对话：按无候选继续，回复照给")
    void recommendFailureDoesNotBreakChat() {
        when(recommendService.recommend(any())).thenThrow(new RuntimeException("amap down"));

        ChatReply reply = service.chat(request("给我推荐一个博物馆"));

        assertTrue(reply.getCandidates().isEmpty(), "候选失败按无候选处理");
        assertFalse(reply.isFallback(), "LLM 正常时回复照常");
    }

    @Test
    @DisplayName("TC-09 行程原文进提示词：城市缺失也如实写'未填写'，不编")
    void missingCityIsStatedNotInvented() {
        ChatRequest req = request("你好");
        req.setCity(null);

        service.chat(req);

        assertTrue(lastPrompt.contains("未填写"), "城市缺失要如实写: " + lastPrompt);
    }

    @Test
    @DisplayName("TC-10 cleanReply：JSON 包一层、围栏、纯文本都要能取出回复")
    void cleanReplyHandlesShapes() {
        assertEquals("你好呀", AgentChatService.cleanReply("{\"reply\":\"你好呀\"}"));
        assertEquals("你好呀", AgentChatService.cleanReply("```json\n{\"reply\":\"你好呀\"}\n```"));
        assertEquals("你好呀", AgentChatService.cleanReply("  你好呀  "));
        assertNull(AgentChatService.cleanReply(null));
        assertNull(AgentChatService.cleanReply("   "));
        assertNull(AgentChatService.cleanReply("{}"));
    }

    private static final String WEATHER_JSON = "{\"city\":\"北京市\",\"forecasts\":["
            + "{\"date\":\"2026-10-23\",\"dayweather\":\"小雨\",\"nightweather\":\"多云\","
            + "\"daytemp\":\"20\",\"nighttemp\":\"15\"},"
            + "{\"date\":\"2026-10-24\",\"dayweather\":\"多云\",\"nightweather\":\"多云\","
            + "\"daytemp\":\"22\",\"nighttemp\":\"16\"}]}";

    private void enableWeather() {
        when(amapMcpService.isEnabled()).thenReturn(true);
        when(amapMcpService.hasTool("maps_weather")).thenReturn(true);
        when(amapMcpService.callTool(anyString(), anyMap())).thenReturn(WEATHER_JSON);
    }

    @Test
    @DisplayName("TC-11 天气问题：高德 MCP 数据进提示词，带日期与温度区间")
    void weatherQuestionEnrichesPrompt() {
        enableWeather();

        ChatReply reply = service.chat(request("明天北京会下雨吗"));

        verify(amapMcpService).callTool("maps_weather", Map.of("city", "北京"));
        assertTrue(lastPrompt.contains("【高德实时信息】（高德 MCP"), lastPrompt);
        assertTrue(lastPrompt.contains("小雨"), lastPrompt);
        assertTrue(lastPrompt.contains("\"nighttemp\":\"15\""), lastPrompt);
        assertTrue(lastPrompt.contains("不要编造"), lastPrompt);
        assertFalse(reply.isFallback());
    }

    @Test
    @DisplayName("TC-12 非天气问题不调高德 MCP（闲聊不打外网）")
    void nonWeatherDoesNotCallMcp() {
        service.chat(request("故宫怎么样"));

        verify(amapMcpService, never()).callTool(anyString(), anyMap());
        assertFalse(lastPrompt.contains("【高德实时信息】（高德 MCP"));
    }

    @Test
    @DisplayName("TC-13 LLM 不可用 + 天气：兜底用高德预报说人话，不甩 JSON")
    void weatherFallbackReadsForecast() {
        withoutLlm();
        enableWeather();

        ChatReply reply = service.chat(request("明天下雨吗"));

        assertTrue(reply.isFallback());
        assertTrue(reply.getReply().contains("高德预报"), reply.getReply());
        assertTrue(reply.getReply().contains("小雨"), reply.getReply());
        assertTrue(reply.getReply().contains("15~20℃"), reply.getReply());
        assertFalse(reply.getReply().contains("forecasts"), "不能把原始 JSON 甩给用户");
    }

    @Test
    @DisplayName("TC-14 MCP 返回错误：不进提示词，也不影响正常回复")
    void mcpFailureIsIgnored() {
        when(amapMcpService.isEnabled()).thenReturn(true);
        when(amapMcpService.hasTool("maps_weather")).thenReturn(true);
        when(amapMcpService.callTool(anyString(), anyMap()))
                .thenReturn("错误：高德 MCP 调用失败（timeout）");

        ChatReply reply = service.chat(request("天气怎么样"));

        assertFalse(lastPrompt.contains("【高德实时信息】（高德 MCP"));
        assertFalse(reply.isFallback());
    }
}
