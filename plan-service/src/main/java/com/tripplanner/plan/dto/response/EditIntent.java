package com.tripplanner.plan.dto.response;

import lombok.Data;

import java.util.List;

/**
 * 一次「对话改稿」的结构化意图（v1.41.0 功能 2）。
 *
 * <p>把用户的自然语言（"第二天下午太赶了，把故宫换成颐和园"）收敛成这个结构，
 * 由 trip-service 落地。目的是让"改行程"这件事有唯一的解释口径 ——
 * 否则同一个意思在不同服务里各解析一遍，必然出现"前端以为改了、后端没改"的漂移。
 *
 * <p>十类动作（含只诊断不改稿的 {@code diagnose}）：
 * <ul>
 *   <li>{@code replace}：把某个景点换成另一个（"把故宫换成颐和园"）</li>
 *   <li>{@code remove}：去掉某个景点（"第二天下午那个不要了"）</li>
 *   <li>{@code add}：新增一个景点（"加个咖啡馆"）</li>
 *   <li>{@code retime}：调整时长（"故宫只留 1 小时"）</li>
 *   <li>{@code diagnose}：只说"太赶了/第二天太满"这类感受，让系统自己算负荷、
 *       给可执行建议（v1.43.0 功能 2B）。它不改行程，落地侧返回诊断结论 + 建议列表</li>
 *   <li>{@code transport}：把交通方式统一换成某一种（"把所有的交通都换成地铁"）</li>
 *   <li>{@code swap}：交换两个景点的先后位置（"交换颐和园和国家博物馆的位置"，v1.50.0）</li>
 *   <li>{@code move}：把景点挪到另一天/另一个时段（"把颐和园挪到第三天"，v1.51.0）</li>
 *   <li>{@code shift}：整体提前/推迟一段时间（"故宫提前半小时"，v1.51.0）</li>
 *   <li>{@code undo}：撤销上一步/回到某个历史版本（"撤销上一步""恢复到 v3"，v1.51.0）</li>
 * </ul>
 */
@Data
public class EditIntent {

    /** replace | remove | add | retime | diagnose | transport | swap | move | shift | undo；解析不出来时为 null */
    private String action;

    /** 要改动的目标景点名（replace/remove/retime/swap/move/shift 用；add/transport/undo 无） */
    private String targetName;

    /** 目标景点所在天（1 基）；没说就是 null，由落地侧自行定位 */
    private Integer day;

    /** move：景点当前所在天（用户说了「把第三天的故宫移到第一天」时用于消歧） */
    private Integer sourceDay;

    /** shift：提前/推迟的分钟数（负数=提前，正数=推迟） */
    private Integer shiftMin;

    /** undo：要回到的版本号；没指定则回到上一版 */
    private Integer versionNum;

    /** 目标时段：morning | afternoon | evening；没说就是 null */
    private String timeOfDay;

    /** replace：换成什么；add：新增什么；transport：换成哪种方式；swap：与谁交换 */
    private String newName;

    /** retime 的目标时长（分钟）；add 的期望时长（分钟） */
    private Integer durationMin;

    /**
     * 是否需要用户先从候选里挑一个具体地点（v1.42.0 功能 2A）。
     *
     * <p>用户说的是"一类需求"而不是地名时（「加个咖啡馆」「换成别的博物馆」）为 true。
     * 此时 {@link #newName} 是"咖啡馆"这类泛指词，<b>绝不能直接落库</b> ——
     * 否则行程里会凭空出现一个没有坐标、没有营业时间的假活动。
     * 落地侧必须先拿候选让用户选，把 newName 换成真实地名再执行。
     */
    private boolean needChoice;

    /** 需要候选时送给推荐接口的查询词（用户原话或抽出的类别词） */
    private String placeQuery;

    /** 用户原始输入，落库与复盘用 */
    private String rawInput;

    /** 解析置信度 0~1，低于阈值时落地侧应先向用户确认而不是硬改 */
    private double confidence;

    /** 是否走了离线规则兜底（LLM 不可用）：质量下降，必须如实告知前端 */
    private boolean fallback;

    /** 解析异常/降级原因；正常时为 null */
    private String notice;

    /** 给用户的解释，例如"理解为：把故宫替换为颐和园" */
    private String summary;

    /**
     * 一句话里拆出的多个意图，按用户说的顺序排列（v1.60.0）。
     *
     * <p>「第二天太赶了，把故宫删了，再加个咖啡馆」是三件事：诊断、删除、添加。
     * 顶层字段仍镜像第一个意图，老客户端照旧读；能拆出两个以上完整意图时这里才有值，
     * 单意图保持 null，避免改变既有响应的形状。
     */
    private List<EditIntent> intents;

    /**
     * 浅拷贝（不含 intents）。
     *
     * <p>多意图响应里顶层字段要镜像第一个意图，但顶层本身<b>不能</b>就是这个列表里的对象：
     * 自引用的 toString / JSON 序列化会无限递归（反向验证时踩过一次 StackOverflow）。
     */
    public EditIntent copy() {
        EditIntent c = new EditIntent();
        c.setAction(action);
        c.setTargetName(targetName);
        c.setDay(day);
        c.setSourceDay(sourceDay);
        c.setShiftMin(shiftMin);
        c.setVersionNum(versionNum);
        c.setTimeOfDay(timeOfDay);
        c.setNewName(newName);
        c.setDurationMin(durationMin);
        c.setNeedChoice(needChoice);
        c.setPlaceQuery(placeQuery);
        c.setRawInput(rawInput);
        c.setConfidence(confidence);
        c.setFallback(fallback);
        c.setNotice(notice);
        c.setSummary(summary);
        return c;
    }

    /** 动作是否完整（replace 必须同时有 targetName 与 newName） */
    public boolean isComplete() {
        if (action == null || action.isBlank()) {
            return false;
        }
        return switch (action) {
            case "replace" -> notBlank(targetName) && notBlank(newName);
            case "remove" -> notBlank(targetName);
            case "add" -> notBlank(newName);
            case "retime" -> notBlank(targetName) || day != null;
            // diagnose 只需要"用户想看看安排合不合理"这一个信息就成立：
            // 说没说第几天都行（没说就由落地侧挑最满的那天）
            case "diagnose" -> true;
            // transport 只要说了换成哪种方式就成立：目标永远是"交通段"本身，
            // 说没说第几天都行（没说就是全程，由落地侧逐段处理）
            case "transport" -> notBlank(newName);
            // swap 必须两个名字都指得出来：交换"谁和谁"缺一个都没法落地
            case "swap" -> notBlank(targetName) && notBlank(newName);
            // move：要么说了目的地（第几天/上午下午晚上），要么说了目标景点；
            // 目的地缺失时落地侧会请用户说清楚，而不是当作"没听懂"丢掉
            case "move" -> notBlank(targetName) && (day != null || notBlank(timeOfDay));
            // shift：必须给出提前/推迟的具体分钟数，且能定位到景点或某一天
            case "shift" -> shiftMin != null && shiftMin != 0
                    && (notBlank(targetName) || day != null);
            // undo：回上一版不需要额外信息；指定版本号也成立
            case "undo" -> true;
            default -> false;
        };
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
