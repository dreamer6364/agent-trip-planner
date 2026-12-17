package com.tripplanner.plan.controller;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.response.ErrorDetail;
import com.tripplanner.plan.agent.AgentObservability;
import com.tripplanner.plan.agent.ReActAgent;
import com.tripplanner.plan.agent.TripPlanningAgent;
import com.tripplanner.plan.agent.chat.AgentChatService;
import com.tripplanner.plan.agent.clarify.PoiClarifyService;
import com.tripplanner.plan.agent.edit.IntentParserService;
import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.dto.request.ChatRequest;
import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.request.PlaceRecommendRequest;
import com.tripplanner.plan.dto.response.ChatReply;
import com.tripplanner.plan.dto.response.ClarifyResponse;
import com.tripplanner.plan.dto.response.EditIntent;
import com.tripplanner.plan.service.PlaceRecommendService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 旅行规划Agent控制器
 */
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
@Tag(name = "旅行规划Agent", description = "基于LangChain的智能旅行规划")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    /** ISSUE-020(1.38.20)：行程为空行程的错误码 —— 外层 envelope 必须由真实成败决定 */
    private static final String PLAN_EMPTY_CODE = "PLAN_NO_ACTIVITIES";
    /** ISSUE-020(1.38.20)：plan-service 未返回任何行程数据 */
    private static final String PLAN_FAILED_CODE = "PLAN_FAILED";
    /** ISSUE-020(1.38.20)：输入解析失败 */
    private static final String PARSE_FAILED_CODE = "PARSE_FAILED";

    private final TripPlanningAgent tripPlanningAgent;
    private final ReActAgent reActAgent;
    private final PoiClarifyService poiClarifyService;
    private final IntentParserService intentParserService;
    private final PlaceRecommendService placeRecommendService;
    private final AgentChatService agentChatService;
    private final AmapMcpService amapMcpService;

    @Value("${zhipu.api-key:${llm.api-key:}}")
    private String apiKey;

    @Value("${zhipu.model:${llm.model:glm-4.5-flash}}")
    private String model;

    @Value("${zhipu.base-url:${llm.base-url:https://open.bigmodel.cn/api/paas/v4}}")
    private String baseUrl;

    @PostMapping("/plan")
    @Operation(summary = "智能旅行规划", description = "根据用户需求自动生成旅行行程")
    public ResponseEntity<ApiResponse<Map<String, Object>>> planTrip(@RequestBody Map<String, String> request) {
        String userRequest = request.get("request");
        if (userRequest == null || userRequest.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("INVALID_REQUEST", "旅行需求描述不能为空"));
        }

        log.info("收到旅行规划请求: {}", userRequest);
        Map<String, Object> result = tripPlanningAgent.planTrip(userRequest);
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @PostMapping("/parse")
    @Operation(summary = "解析旅行输入", description = "将原始文本解析为结构化的地点、餐饮和时间信息")
    public ResponseEntity<ApiResponse<Map<String, Object>>> parseInput(@RequestBody Map<String, String> request) {
        String rawInput = request.get("rawInput");
        String timeStart = request.get("timeStart");
        String timeEnd = request.get("timeEnd");
        String transportMode = request.get("transportMode");
        String pace = request.get("pace");
        String city = request.get("city");

        if (rawInput == null || rawInput.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("INVALID_REQUEST", "旅行需求描述不能为空"));
        }

        log.info("收到解析请求: rawInput={}, pace={}, city={}", rawInput, pace, city);
        Map<String, Object> result = tripPlanningAgent.parseInput(rawInput, timeStart, timeEnd, transportMode, pace, city);
        return ResponseEntity.ok(parseEnvelope(result));
    }

    @PostMapping("/react-plan")
    @Operation(summary = "ReAct Agent 规划", description = "使用ReAct循环（推理-行动-观察）进行旅行规划，支持工具调用")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reactPlan(@RequestBody Map<String, String> request) {
        String rawInput = request.get("rawInput");
        String timeStart = request.getOrDefault("timeStart", "");
        String timeEnd = request.getOrDefault("timeEnd", "");
        String transportMode = request.getOrDefault("transportMode", "mixed");
        String city = request.get("city");

        if (rawInput == null || rawInput.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("INVALID_REQUEST", "旅行需求描述不能为空"));
        }

        log.info("收到ReAct规划请求: rawInput={}", rawInput);

        // ReAct 循环依赖工具调用，仍走 OpenAiChatModel 并固定旧模型 glm-4-flash：
        // 主流程已切 glm-4.5-flash（推理模型，工具路径无法注入关闭思考参数，见 ZhipuChatModel）
        ChatLanguageModel chatModel = OpenAiChatModel.builder()
                .apiKey(apiKey)
                .modelName("glm-4-flash")
                .baseUrl(baseUrl)
                .temperature(0.7)
                .timeout(java.time.Duration.ofSeconds(180))
                .maxTokens(4096)
                .logRequests(true)
                .logResponses(true)
                .build();

        Map<String, Object> result = reActAgent.executeReActLoop(
                chatModel, rawInput, timeStart, timeEnd, transportMode, city);
        result.put("success", true);
        result.put("method", "react-loop");
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/plan-itinerary")
    @Operation(summary = "LLM生成完整行程", description = "根据景点列表、距离矩阵，由LLM直接生成精确到分钟的完整行程规划")
    public ResponseEntity<ApiResponse<Map<String, Object>>> planItinerary(@RequestBody Map<String, Object> request) {
        String rawInput = (String) request.getOrDefault("rawInput", "");
        String timeStart = (String) request.getOrDefault("timeStart", "");
        String timeEnd = (String) request.getOrDefault("timeEnd", "");
        String distanceMatrix = (String) request.getOrDefault("distanceMatrix", "无");

        List<Map<String, Object>> places = (List<Map<String, Object>>) request.getOrDefault("places", List.of());
        List<Map<String, Object>> meals = (List<Map<String, Object>>) request.getOrDefault("meals", List.of());
        String requestCity = (String) request.getOrDefault("city", "");
        String pace = (String) request.getOrDefault("pace", "moderate");
        // 换版规划：同主题不同内容，排除基准版本已用 POI，并携带基准行程摘要供 LLM 避开相同组合
        boolean variant = "true".equalsIgnoreCase(String.valueOf(request.getOrDefault("variant", "false")));
        java.util.List<String> excludePois = new java.util.ArrayList<>();
        if (request.get("excludePois") instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    excludePois.add(String.valueOf(item).trim());
                }
            }
        }
        String basePlanSummary = request.get("basePlanSummary") instanceof String s ? s : null;
        com.tripplanner.plan.agent.VariantSpec variantSpec =
                new com.tripplanner.plan.agent.VariantSpec(variant, excludePois, basePlanSummary);

        // 负向偏好（1.37.0）：解析层透传的类别码（museum/…）与点名排除项；
        // 不传或传空时 plan 层仍会从 rawInput 兜底推导，二者合并后生效
        java.util.List<String> avoidTokens = new java.util.ArrayList<>();
        if (request.get("avoid") instanceof List<?> avoidList) {
            for (Object item : avoidList) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    avoidTokens.add(String.valueOf(item).trim());
                }
            }
        }
        com.tripplanner.plan.agent.AvoidSpec avoidSpec = com.tripplanner.plan.agent.AvoidSpec.of(avoidTokens);

        log.info("收到行程规划请求: places={}, meals={}, city={}, pace={}, variant={}, exclude={}, avoid={}, summary={}",
                places.size(), meals.size(), requestCity, pace, variant, excludePois.size(),
                avoidSpec.isEmpty() ? "无" : avoidSpec, basePlanSummary == null ? "无" : basePlanSummary.length() + "字符");
        Map<String, Object> result = tripPlanningAgent.planDetailedItinerary(
                rawInput, places, meals, timeStart, timeEnd, distanceMatrix, requestCity, pace,
                variantSpec, avoidSpec);
        return ResponseEntity.ok(itineraryEnvelope(result));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/plan-itinerary/enhanced-fallback")
    @Operation(summary = "素材增强兜底规划",
            description = "主路径规划失败后的兜底升级：目的地命中静态城市表用静态景点作素材，"
                    + "不在则用高德在线 POI 作素材，再调一次 LLM 生成行程（只试一次）；"
                    + "仍失败返回失败信封，由调用方回落确定性兜底")
    public ResponseEntity<ApiResponse<Map<String, Object>>> enhancedFallbackItinerary(
            @RequestBody Map<String, Object> request) {
        String rawInput = (String) request.getOrDefault("rawInput", "");
        String timeStart = (String) request.getOrDefault("timeStart", "");
        String timeEnd = (String) request.getOrDefault("timeEnd", "");
        String requestCity = (String) request.getOrDefault("city", "");
        String pace = (String) request.getOrDefault("pace", "moderate");
        List<Map<String, Object>> places = (List<Map<String, Object>>) request.getOrDefault("places", List.of());
        List<Map<String, Object>> meals = (List<Map<String, Object>>) request.getOrDefault("meals", List.of());
        log.info("素材增强兜底请求: city={}, pace={}, places={}, meals={}",
                requestCity, pace, places.size(), meals.size());
        Map<String, Object> result = tripPlanningAgent.enhancedFallbackPlan(
                rawInput, requestCity, timeStart, timeEnd, pace, places, meals);
        if (result == null) {
            log.warn("素材增强兜底未产出可用行程, 返回失败信封交调用方回落确定性兜底");
            return ResponseEntity.ok(failure(PLAN_EMPTY_CODE, "素材增强兜底未产出可用行程", Map.of()));
        }
        return ResponseEntity.ok(itineraryEnvelope(result));
    }

    /**
     * 行程规划结果信封（ISSUE-020, 1.38.20）。
     *
     * <p>{@code TripPlanningAgent} 把真实成败写在 {@code result.success = !activities.isEmpty()}，
     * 但此前 Controller 一律用 {@code ApiResponse.success(result)} 包装 —— 外层恒为 true，
     * 下游 trip-service 的 {@code !itineraryResult.isSuccess()} 判断永不成立，
     * 于是"零活动"的失败结果照样把行程标记为 completed。
     *
     * <p>HTTP 仍返回 200（保持既有调用契约，不改变网关/Feign/WebClient 的错误处理路径），
     * 由 {@code success=false} + {@code error.code} 表达失败；{@code data} 保留原始 result，
     * 便于下游读取 fallback 标记做诊断。
     */
    private ApiResponse<Map<String, Object>> itineraryEnvelope(Map<String, Object> result) {
        if (result == null) {
            return failure(PLAN_FAILED_CODE, "plan-service 未返回任何行程数据", Map.of());
        }
        boolean innerOk = Boolean.TRUE.equals(result.get("success"));
        List<?> activities = result.get("activities") instanceof List<?> acts ? acts : List.of();
        if (innerOk && !activities.isEmpty()) {
            return ApiResponse.success(result);
        }
        String message = innerOk
                ? "未生成任何行程活动：LLM 与本地回退均无可用结果"
                : "plan-service 行程规划失败";
        log.warn("行程规划结果为失败: activities={}, fallback={}", activities.size(), result.get("fallback"));
        return failure(PLAN_EMPTY_CODE, message, result);
    }

    /** 输入解析结果信封：解析失败（success=false）必须如实上报，否则下游会带着空地点继续规划 */
    private ApiResponse<Map<String, Object>> parseEnvelope(Map<String, Object> result) {
        if (result == null) {
            return failure(PARSE_FAILED_CODE, "plan-service 未返回任何解析数据", Map.of());
        }
        if (Boolean.TRUE.equals(result.get("success"))) {
            return ApiResponse.success(result);
        }
        log.warn("输入解析结果为失败: city={}", result.get("city"));
        return failure(PARSE_FAILED_CODE, "输入解析失败", result);
    }

    private ApiResponse<Map<String, Object>> failure(String code, String message, Map<String, Object> data) {
        return ApiResponse.<Map<String, Object>>builder()
                .success(false)
                .data(data)
                .error(ErrorDetail.builder().code(code).message(message).build())
                .build();
    }

    /**
     * 模糊需求澄清（v1.39.0）：把"想找个安静点的古镇"这类描述摊开成可选候选 + 澄清问题。
     *
     * <p>与 {@code /plan} 的区别：这里**不生成行程**，只做多轮收敛。用户勾选候选、
     * 回答/补充之后，前端把结果并入 rawInput 再走正常创建流程。
     *
     * <p>HTTP 恒为 200（沿用本 Controller 既有契约），成败由 body 里的 {@code success}
     * 表达 —— 降级（LLM 不可用但 POI 给了候选）仍算可用，前端按 {@code fallback} 提示。
     */
    @PostMapping("/clarify")
    @Operation(summary = "模糊需求澄清", description = "把模糊描述转成候选景点 + 澄清问题，支持多轮选择与补充")
    public ResponseEntity<ApiResponse<ClarifyResponse>> clarify(@Valid @RequestBody ClarifyRequest request) {
        log.info("收到澄清请求: round={}, city={}, selected={}, exclude={}, rawInput={}",
                request.getRound(), request.getCity(),
                request.getSelected() == null ? 0 : request.getSelected().size(),
                request.getExclude() == null ? 0 : request.getExclude().size(),
                request.getRawInput());
        long started = System.nanoTime();
        ClarifyResponse result = poiClarifyService.clarify(request);
        long durationMs = (System.nanoTime() - started) / 1_000_000L;
        AgentObservability.recordClarify(durationMs, result.isSuccess(), result.isFallback());
        log.info("澄清完成: durationMs={}, success={}, fallback={}",
                durationMs, result.isSuccess(), result.isFallback());
        if (!result.isSuccess()) {
            log.warn("澄清失败: notice={}", result.getNotice());
        }
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /** Agent 侧轻量运行指标：澄清/MCP/工具的调用量、成功率与耗时分布（v1.57.0）。 */
    @GetMapping("/observability")
    @Operation(summary = "Agent 运行指标", description = "进程内澄清、MCP、工具调用的轻量指标快照，重启后归零")
    public ResponseEntity<ApiResponse<Map<String, Object>>> observability() {
        return ResponseEntity.ok(ApiResponse.success(AgentObservability.snapshot()));
    }

    /**
     * 对话改稿：把一句自然语言改成结构化编辑意图（v1.41.0 功能 2）。
     *
     * <p>与 {@code /clarify} 一样，这里<b>不落地任何修改</b>，只做"这句话是什么意思"的收敛；
     * 真正的改写由 trip-service 拿着这个意图去执行并生成新版本。职责分开的好处是：
     * 解析错了不会污染行程数据，落地失败了意图仍在，可以重试。
     *
     * <p>HTTP 恒为 200：解析不出来也是正常业务结果（{@code action=null}），
     * 不是服务端错误 —— 前端据此请用户换个说法，而不是弹一个 500。
     */
    @PostMapping("/parse-edit-intent")
    @Operation(summary = "解析改稿意图", description = "把「把故宫换成颐和园」这类自然语言转成 replace/remove/add/retime 结构化意图")
    public ResponseEntity<ApiResponse<EditIntent>> parseEditIntent(@Valid @RequestBody EditIntentRequest request) {
        log.info("收到改稿意图请求: city={}, activities={}, rawInput={}",
                request.getCity(),
                request.getActivities() == null ? 0 : request.getActivities().size(),
                request.getRawInput());
        EditIntent result = intentParserService.parseMulti(request);
        if (!result.isComplete()) {
            log.warn("改稿意图不完整: action={}, notice={}", result.getAction(), result.getNotice());
        }
        if (result.getIntents() != null) {
            log.info("一句话拆出 {} 个意图: actions={}", result.getIntents().size(),
                    result.getIntents().stream().map(EditIntent::getAction).toList());
        }
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /**
     * 按类别/需求推荐真实地点（v1.42.0 功能 2A）。
     *
     * <p>用户说「加个咖啡馆」「换个别的博物馆」时给的是需求而不是地名，
     * 这里把它换成一批真实候选供用户挑选。候选可能来自高德检索，也可能来自
     * 内置地标兜底（{@code source} 字段如实标注），前端据此决定要不要提示
     * "这些是通用推荐"。
     *
     * <p>HTTP 恒为 200：一条候选都找不到也是正常业务结果 —— 宁可返回空候选让上游
     * 请用户说出具体名字，也不能把"咖啡馆"这种泛指词当地名返回。
     */
    @PostMapping("/recommend-places")
    @Operation(summary = "推荐地点", description = "按「咖啡馆/博物馆」这类类别词给出真实候选地点供用户挑选")
    public ResponseEntity<ApiResponse<Map<String, Object>>> recommendPlaces(@RequestBody PlaceRecommendRequest request) {
        if (request == null) {
            request = new PlaceRecommendRequest();
        }
        log.info("收到地点推荐请求: city={}, query={}, exclude={}",
                request.getCity(), request.getQuery(),
                request.getExclude() == null ? 0 : request.getExclude().size());
        return ResponseEntity.ok(ApiResponse.success(placeRecommendService.recommend(request)));
    }

    /**
     * 对话助手：改稿指令之外的话在这里聊（v1.44.0 功能 3）。
     *
     * <p>与 {@link #parseEditIntent} 的分工：那个判断"这是不是改稿指令"；
     * 这里处理"不是改稿指令"的情况 —— 打招呼、问行程、求推荐。
     * 求推荐的轮次会附一批真实候选（{@code candidates}），trip-service 存进
     * 助手消息，用户点一张卡就加进行程。
     *
     * <p>HTTP 恒为 200：LLM 不可用时走规则兜底文案（{@code fallback=true}），
     * 对话功能不因此整体不可用 —— 本机 Zhipu 反复 429 是常态，
     * "一会儿接不上大脑"不能表现为"助手死了"。
     */
    @PostMapping("/chat")
    @Operation(summary = "对话助手", description = "非改稿的聊天/提问/求推荐：带行程上下文生成自然回复，推荐轮附真实候选")
    public ResponseEntity<ApiResponse<ChatReply>> chat(@Valid @RequestBody ChatRequest request) {
        log.info("收到对话请求: city={}, activities={}, history={}, message={}",
                request.getCity(),
                request.getActivities() == null ? 0 : request.getActivities().size(),
                request.getHistory() == null ? 0 : request.getHistory().size(),
                request.getMessage());
        return ResponseEntity.ok(ApiResponse.success(agentChatService.chat(request)));
    }

    @GetMapping("/health")
    @Operation(summary = "Agent健康检查")
    public ResponseEntity<ApiResponse<Map<String, Object>>> health() {
        return ResponseEntity.ok(ApiResponse.success(Map.of(
            "status", "UP",
            "service", "TripPlanningAgent",
            "model", model
        )));
    }

    /**
     * 高德 MCP 连接状态（v1.54.0）。
     *
     * <p>首次访问会触发 initialize + tools/list，因此能真实验证 key 与网络是否可用；
     * 返回体只有工具名，不含 key 与完整 URL。MCP 不可用时 connected=false，
     * agent 仍按原有工具工作，不算服务错误，HTTP 恒为 200。
     */
    @GetMapping("/mcp/status")
    @Operation(summary = "高德 MCP 状态", description = "返回高德 MCP 是否启用、是否连通、已发现的工具名；不含 key")
    public ResponseEntity<ApiResponse<AmapMcpService.Status>> mcpStatus() {
        return ResponseEntity.ok(ApiResponse.success(amapMcpService.status()));
    }
}
