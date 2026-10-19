package com.tripplanner.plan.dto.response;

import lombok.Data;

/**
 * 一次「对话改稿」的结构化意图（v1.41.0 功能 2）。
 *
 * <p>把用户的自然语言（"第二天下午太赶了，把故宫换成颐和园"）收敛成这个结构，
 * 由 trip-service 落地。目的是让"改行程"这件事有唯一的解释口径 ——
 * 否则同一个意思在不同服务里各解析一遍，必然出现"前端以为改了、后端没改"的漂移。
 *
 * <p>六类动作 + 一类诊断：
 * <ul>
 *   <li>{@code replace}：把某个景点换成另一个（"把故宫换成颐和园"）</li>
 *   <li>{@code remove}：去掉某个景点（"第二天下午那个不要了"）</li>
 *   <li>{@code add}：新增一个景点（"加个咖啡馆"）</li>
 *   <li>{@code retime}：调整时间/时长（"别那么赶"、"第二天延长到 4 小时"）</li>
 *   <li>{@code diagnose}：只说"太赶了/第二天太满"这类感受，让系统自己算负荷、
 *       给可执行建议（v1.43.0 功能 2B）。它不改行程，落地侧返回诊断结论 + 建议列表</li>
 *   <li>{@code transport}：把交通方式统一换成某一种（"把所有的交通都换成地铁"）</li>
 *   <li>{@code swap}：交换两个景点的先后位置（"交换颐和园和国家博物馆的位置"，v1.50.0）</li>
 * </ul>
 */
@Data
public class EditIntent {

    /** replace | remove | add | retime | diagnose | transport | swap；解析不出来时为 null */
    private String action;

    /** 要改动的目标景点名（replace/remove/retime/swap 用；add/transport 无） */
    private String targetName;

    /** 目标景点所在天（1 基）；没说就是 null，由落地侧自行定位 */
    private Integer day;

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
            default -> false;
        };
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
