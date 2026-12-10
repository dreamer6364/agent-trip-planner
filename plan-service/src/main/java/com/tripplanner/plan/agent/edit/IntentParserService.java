package com.tripplanner.plan.agent.edit;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.common.util.PlacePhraseRules;
import com.tripplanner.plan.agent.ZhipuChatModel;
import com.tripplanner.plan.agent.clarify.ClarifySupport;
import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;

import java.util.regex.Pattern;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 「对话改稿」的自然语言 → 结构化意图（v1.41.0 功能 2）。
 *
 * <p>用户说的是"第二天下午太赶了，把故宫换成颐和园"，落地代码需要的是
 * {@code action=replace, targetName=故宫, newName=颐和园, day=2}。这层就负责这一次收敛。
 *
 * <h3>为什么必须有离线兜底</h3>
 * 和澄清功能同一个理由：LLM 会超时、会被限流（本机 Zhipu 反复 429）、可能没配 key。
 * 若失败就返回"听不懂"，用户会觉得整个功能坏了。所以规则兜底不是可选优化，
 * 而是让功能在 LLM 不可用时仍然可用的必要条件 —— 只是会带 {@code fallback=true}
 * 如实告诉前端，由前端决定要不要提示。
 *
 * <h3>规则的边界</h3>
 * 规则只处理四类动作里最常见的中文说法，不追求覆盖所有表述；
 * 覆盖不到的返回 {@code confidence} 很低的不完整意图，由落地侧要求用户再说清楚，
 * 而不是猜一个去硬改行程 —— 改错行程比没改更糟。
 */
@Slf4j
@Service
public class IntentParserService {

    @Value("${zhipu.api-key:${llm.api-key:}}")
    private String apiKey;

    @Value("${zhipu.model:${llm.model:glm-4.5-flash}}")
    private String model;

    @Value("${zhipu.base-url:${llm.base-url:https://open.bigmodel.cn/api/paas/v4}}")
    private String baseUrl;

    /** 改稿是交互中的动作，超时要比离线规划短得多（用户还在等） */
    @Value("${plan.edit-intent.timeout-seconds:30}")
    private int timeoutSeconds;

    @Value("${plan.edit-intent.temperature:0.1}")
    private double temperature;

    @Value("${plan.edit-intent.max-tokens:1024}")
    private int maxTokens;

    /**
     * 解析一句改稿指令。
     *
     * @return 意图；解析不出来时返回 action 为空的意图（由调用方提示用户换个说法），
     *         不会返回 null —— 返回 null 会让调用方各自写判空，迟早漏一处。
     */
    public EditIntent parse(EditIntentRequest request) {
        return resolve(callLlm(request), request);
    }

    /**
     * 解析一句可能包含多个动作的话（v1.60.0）。
     *
     * <p>「第二天太赶了，把故宫删了，再加个咖啡馆」是一句话里的三件事；只解析出第一个，
     * 用户会以为后两件被听进去了。这里先按小句逐个解析，凑够两个完整意图才走多意图路径；
     * 否则退回原来的单意图解析（含 LLM 与全套守卫），老行为一点不改。
     *
     * <p>多意图路径刻意只用规则：本机 LLM 429 是常态，逐句再调三次只会把对话拖到超时；
     * 而这三件事的动词（太赶/删了/加个）规则都能稳定识别。兜底标记如实置为 true。
     * 幻觉地名/量词猜名等守卫仍由 {@link #resolve} 的唯一出口统一把关。
     */
    public EditIntent parseMulti(EditIntentRequest request) {
        List<String> segments = MultiIntentSplitter.split(request == null ? null : request.getRawInput());
        List<EditIntent> parts = new ArrayList<>();
        for (String segment : segments) {
            EditIntent one = parseSegment(request, segment);
            if (one != null) {
                parts.add(one);
            }
        }
        if (parts.size() < 2) {
            return parse(request);
        }
        // 顶层必须是副本：直接把 parts.get(0) 再塞进它自己的 intents，
        // Jackson 序列化与 Lombok toString 都会自引用递归。
        EditIntent head = parts.get(0).copy();
        head.setIntents(List.copyOf(parts));
        return head;
    }

    /**
     * 每个候选小句仍走 resolve 唯一出口；泛指候选按整句话检索。
     *
     * <p>顿号只是候选分隔：「把故宫、颐和园删了」切开后只有「颐和园删了」完整，
     * 凑不够两个完整意图，parseMulti 会整句退回单意图路径（不会落地两次半截删除）。
     */
    private EditIntent parseSegment(EditIntentRequest request, String segment) {
        EditIntent one = resolve(null, segmentRequest(request, segment));
        if (one == null || !one.isComplete()) {
            return null; // 寒暄/听不懂的小句不阻断其它小句，也不占一个动作名额
        }
        one.setRawInput(request.getRawInput());
        if (one.isNeedChoice()) {
            // 推荐要按整句话检索（「再加个咖啡馆」比「咖啡馆」信息多）
            one.setPlaceQuery(request.getRawInput());
        }
        return one;
    }

    /** 复制一份请求，只把当前小句当作 rawInput；上下文（历史/活动/记忆）原样保留 */
    private static EditIntentRequest segmentRequest(EditIntentRequest base, String segment) {
        EditIntentRequest r = new EditIntentRequest();
        r.setRawInput(segment);
        if (base != null) {
            r.setCity(base.getCity());
            r.setActivities(base.getActivities());
            r.setHistory(base.getHistory());
            r.setMemories(base.getMemories());
            r.setRound(base.getRound());
        }
        return r;
    }

    /**
     * 在「LLM 结果」与「规则兜底」之间做选择（包级可见以便直接测试）。
     *
     * <p>关键判断：LLM 结果必须<b>完整</b>才采用。只判非空不够 —— 本机 LLM 抖动时会返回
     * 「有 action 但缺 newName」这种半成品，直接采用就让整轮改稿失败，
     * 而规则本来能解析出来（实测「加个咖啡馆」就是这样丢的）。
     */
    EditIntent resolve(EditIntent llmIntent, EditIntentRequest request) {
        EditIntent chosen;
        if (llmIntent != null && llmIntent.isComplete()
                && !hallucinatedNameOnRequest(llmIntent, request)
                && !quantifierBatchGuess(llmIntent, request)
                && !swapMisreadAsReplace(llmIntent, request)
                && !undoMisreadAsEdit(llmIntent, request)
                && !moveMisreadAsEdit(llmIntent, request)
                && !shiftMisreadAsRetime(llmIntent, request)
                && !shiftTargetNotInRaw(llmIntent, request)) {
            chosen = llmIntent;
        } else {
            chosen = EditIntentRules.parse(request);
            chosen.setFallback(true);
            chosen.setRawInput(request.getRawInput());
            if (!chosen.isComplete()) {
                chosen.setNotice("没能理解这句改稿指令");
            }
        }
        // 唯一出口：指代补全（v1.45.0）→ 简称补全（v1.62.0）→ 泛指闸门（v1.42.0）。
        // LLM 路径里的 targetName 经常就是一个「它」——两条路径都必须从这里出去，
        // 写成两条 return 必然出现"LLM 那条忘了补"的漏项（ISSUE-052 的教训）。
        EditIntent afterAnaphora = EditIntentRules.resolveAnaphora(chosen, request);
        return markNeedChoice(resolveShortName(afterAnaphora, request), request);
    }

    /**
     * 用行程里的真实活动名补全用户口语简称（v1.62.0）。
     *
     * <p>用户说「把博物馆换成咖啡店」，行程里真实景点叫「警察局博物馆」时，
     * 解析出的 targetName=博物馆 在落地侧按精确/前缀都定位不到，整轮改稿就此失败。
     * 这里在 resolve 唯一出口对照 activities 补成真实全名，LLM 与规则两条路径都覆盖；
     * 放在出口而不是各解析分支里，是为了让"漏补"在结构上不可能（ISSUE-052 的教训）。
     *
     * <p>三条硬约束：
     * <ol>
     *   <li>只补原话里确实写出来的词 —— LLM 幻觉出的目标不能借"补全"变成真景点被误删；</li>
     *   <li>只补要定位的对象：targetName，以及 swap 的 newName（交换"谁和谁"）；
     *       add/replace 的 newName 是用户要写入的新地点，绝不改写；</li>
     *   <li>多个候选含同一简称时不补 —— 不替用户挑那个可能改错的对象。</li>
     * </ol>
     */
    static EditIntent resolveShortName(EditIntent intent, EditIntentRequest request) {
        if (intent == null || request == null || request.getActivities() == null
                || request.getActivities().isEmpty()) {
            return intent;
        }
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        String target = intent.getTargetName();
        if (target != null && !target.isBlank() && raw.contains(target.trim())) {
            String real = EditIntentRules.matchActivityName(request.getActivities(), target);
            if (real != null && !real.equals(target)) {
                intent.setTargetName(real);
                String summary = intent.getSummary();
                if (summary != null && summary.contains(target)) {
                    intent.setSummary(summary.replace(target, real));
                }
            }
        }
        // swap 的 newName 同样是行程里要定位的活动，不是要写入的新地点
        if ("swap".equals(intent.getAction())) {
            String other = intent.getNewName();
            if (other != null && !other.isBlank() && raw.contains(other.trim())) {
                String real = EditIntentRules.matchActivityName(request.getActivities(), other);
                if (real != null && !real.equals(other)) {
                    intent.setNewName(real);
                }
            }
        }
        return intent;
    }

    /**
     * 「请求句 + 新地名不是用户原话里的词」= LLM 在替用户编地名，必须拒绝（v1.44.1）。
     *
     * <p>线上真出过：用户说「推荐个老字号涮肉」，LLM 自作主张把已有店名
     * 「壹条龙涮肉(前门大街店)」填进 newName 直接 add —— 用户明明在征询，
     * 行程却被静默塞进一个景点。请求句的 newName 必须是用户<b>自己写出来的词</b>
     * （那样它会走泛指闸门出候选）；否则宁可当没解析出来，交给对话/推荐链路。
     */
    private static boolean hallucinatedNameOnRequest(EditIntent intent, EditIntentRequest request) {
        String action = intent.getAction();
        if (!"add".equals(action) && !"replace".equals(action)) {
            return false; // remove/retime 不写新地名，不存在编造
        }
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        if (!PlacePhraseRules.isRequestSentence(raw)) {
            return false;
        }
        String newName = intent.getNewName();
        return newName == null || !raw.contains(newName.trim());
    }

    /** 强量词（刻意不含裸「都」：「成都不要了」里就有「都」，会误伤真地名） */
    private static final Pattern STRONG_QUANTIFIER = Pattern.compile("所有的?|全部的?|全都");

    /**
     * 「量词批指令 + LLM 猜了一个具体目标」必须拒绝（v1.46.0 ISSUE-061）。
     *
     * <p>线上真出过：用户说「把所有的都删了」，LLM 自作主张把第一天的午餐填进
     * targetName，一条真活动被静默删掉 —— 猜错了还执行，比没听懂更糟。
     * 带「所有/全部/全都」的句子里，删除/替换的目标必须是用户<b>原话里写出来的
     * 名字</b>；否则退回规则兜底（量词剥空 → 请用户说清楚），
     * 绝不拿猜的名字执行破坏性动作。
     */
    private static boolean quantifierBatchGuess(EditIntent intent, EditIntentRequest request) {
        String action = intent.getAction();
        if (!"remove".equals(action) && !"replace".equals(action)) {
            return false;
        }
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        if (!STRONG_QUANTIFIER.matcher(raw).find()) {
            return false;
        }
        String target = intent.getTargetName();
        return target != null && !target.isBlank() && !raw.contains(target.trim());
    }

    /** 交换动词（与 EditIntentRules 的交换规则同一口径） */
    private static final Pattern SWAP_VERB = Pattern.compile("互换|交换|对调|调换");

    /**
     * 「原话是交换 + LLM 返回 replace」必须拒绝（v1.50.0）。
     *
     * <p>用户实测：「请你帮我交换颐和园和国家博物馆的位置」被 LLM 判成
     * {@code replace(颐和园 → 国家博物馆)}，一条真活动被静默换成另一条的重复副本。
     * 交换只调先后、不改变"行程里有哪些景点"，被当成替换执行就是数据破坏。
     * 原话里带交换动词时一律退回规则兜底（规则能识别 swap；就算规则也认不出，
     * 最坏也只是回一句"没理解"，绝不会执行破坏性的 replace）。
     */
    private static boolean swapMisreadAsReplace(EditIntent intent, EditIntentRequest request) {
        if (!"replace".equals(intent.getAction())) {
            return false;
        }
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        return SWAP_VERB.matcher(raw).find();
    }

    /**
     * 「原话是撤销/回到历史版本 + LLM 返回了改稿动作」必须拒绝（v1.51.0）。
     *
     * <p>撤销是把当前版本指回历史，不是删除/替换某个景点。LLM 偶尔会把
     * 「恢复到 v3」里的 v3 当成一个地名，或者把「撤销上一步」判成 remove；
     * 一旦执行，用户想回退却把行程改得更远。
     */
    private static boolean undoMisreadAsEdit(EditIntent intent, EditIntentRequest request) {
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        return EditIntentRules.isUndoSentence(raw) && !"undo".equals(intent.getAction());
    }

    /**
     * 「原话是把景点挪到另一天/另一个时段 + LLM 返回了其它动作」必须拒绝（v1.51.0）。
     *
     * <p>「把故宫改到第三天」里的「第三天」不是新景点名。LLM 若判成
     * replace(故宫 → 第三天) 或 remove，会把一个真实活动改没。
     */
    private static boolean moveMisreadAsEdit(EditIntent intent, EditIntentRequest request) {
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        return EditIntentRules.isMoveSentence(raw) && !"move".equals(intent.getAction());
    }

    /**
     * 「原话是提前/推迟一段时间 + LLM 返回 retime」必须拒绝（v1.51.0）。
     *
     * <p>「故宫提前半小时」的 30 分钟是<b>开始时刻的位移</b>，不是游览时长。
     * 当成 retime 落地会把故宫从 3 小时压成 30 分钟 —— 语义正好相反。
     */
    private static boolean shiftMisreadAsRetime(EditIntent intent, EditIntentRequest request) {
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        return EditIntentRules.isShiftSentence(raw) && !"shift".equals(intent.getAction());
    }

    /**
     * 「原话是提前/推迟 + LLM 却填了原话里没有的景点名」必须拒绝（v1.51.0）。
     *
     * <p>线上实测：「把第二天整体推迟半小时」被 LLM 判成"把杭州动物园推迟 30 分钟"——
     * 杭州动物园确实在行程里，用户却根本没点名，一次整天平移被悄悄缩成单点平移。
     * shift 的目标必须是用户<b>自己写出来的词</b>；写不出名字时作用范围由天/时段
     * 决定，规则能从原话里稳定得出这个结果，退回规则即可。
     */
    private static boolean shiftTargetNotInRaw(EditIntent intent, EditIntentRequest request) {
        if (!"shift".equals(intent.getAction())) {
            return false;
        }
        String raw = request.getRawInput() == null ? "" : request.getRawInput();
        if (!EditIntentRules.isShiftSentence(raw)) {
            return false;
        }
        String target = intent.getTargetName();
        return target != null && !target.isBlank() && !raw.contains(target.trim());
    }

    /**
     * 判定"要不要先给用户候选"，是解析的<b>唯一出口</b>（v1.42.0 功能 2A）。
     *
     * <p>LLM 路径和规则兜底路径都必须从这里出去。写成两条分支各判一次，
     * 必然出现"LLM 那条忘了判"的漏项（ISSUE-052 的教训）；放在唯一出口，
     * 漏判在结构上就不可能发生。
     *
     * <p>只认 add / replace：只有这两个动作会往行程里<b>写入新地名</b>，
     * remove / retime 改的是已有的东西，不存在"造出一个假地点"的问题。
     */
    private static EditIntent markNeedChoice(EditIntent intent, EditIntentRequest request) {
        if (intent == null) {
            return intent;
        }
        String action = intent.getAction();
        if (!"add".equals(action) && !"replace".equals(action)) {
            return intent;
        }
        String newName = intent.getNewName();
        if (newName == null || newName.isBlank()) {
            return intent;
        }
        if (!PlacePhraseRules.isVague(newName)) {
            return intent;
        }
        intent.setNeedChoice(true);
        // 推荐服务会自己从原话里抽类别关键词；原话信息量最大，别在这里提前裁剪
        intent.setPlaceQuery(request.getRawInput());
        return intent;
    }

    EditIntent callLlm(EditIntentRequest request) {
        if (ClarifySupport.blank(apiKey)) {
            log.warn("未配置 LLM apiKey，改稿意图走规则兜底");
            return null;
        }
        String prompt = EditIntentRules.buildPrompt(request);
        try {
            ZhipuChatModel chatModel = new ZhipuChatModel(
                    baseUrl, apiKey, model, temperature, maxTokens, Duration.ofSeconds(timeoutSeconds));
            ChatResponse resp = chatModel.chat(ChatRequest.builder()
                    .messages(List.of(UserMessage.from(prompt)))
                    .build());
            String text = resp == null || resp.aiMessage() == null ? null : resp.aiMessage().text();
            JsonNode root = ClarifySupport.extractJsonObject(text);
            if (root == null) {
                log.warn("改稿意图返回不可解析");
                return null;
            }
            EditIntent out = EditIntentRules.fromJson(root, request.getRawInput());
            if (out == null || !out.isComplete()) {
                log.warn("改稿意图不完整，走规则兜底");
                return null;
            }
            return out;
        } catch (Exception e) {
            log.warn("改稿意图调用大模型失败，转规则兜底: err={}", e.toString());
            return null;
        }
    }
}
