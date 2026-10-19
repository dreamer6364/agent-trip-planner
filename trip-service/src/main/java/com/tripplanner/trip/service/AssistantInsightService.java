package com.tripplanner.trip.service;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.GeoUtils;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanMapClient;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.TripVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 助手确定性能力：版本对比/版本列表、交通耗时查询。
 *
 * <p>这些问题都有可核对的数据来源（版本 activities JSON、行程里的
 * travel_duration_min、plan-service 的真实路线），不需要也不应该交给 LLM
 * 自由发挥。走本地规则能保证：
 * <ul>
 *   <li>版本数字对得上，不会把 v1 和 v3 说成 v2；</li>
 *   <li>交通时间来自实际路线或已落库的路线数据，而不是模型猜一个数；</li>
 *   <li>plan-service 或 LLM 暂时不可用时，这两类问题仍然能回答。</li>
 * </ul>
 *
 * <p>只处理“提问”，不改行程；真正的改稿仍由 {@link TripChatService} 的
 * parse-edit-intent + {@link AlternativeService} 完成。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantInsightService {

    private static final int VERSION_PAGE_SIZE = 50;

    private static final DateTimeFormatter VERSION_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private static final String NUM = "\\d+|[一二两三四五六七八九十]+";

    private static final Pattern VERSION_REF = Pattern.compile(
            "(?i)(?<![a-z])v\\s*(\\d+)|版本\\s*(" + NUM + ")|第\\s*(" + NUM + ")\\s*版");

    private static final Pattern DAY_REF = Pattern.compile(
            "第\\s*(" + NUM + ")\\s*天|(?i)(?<![a-z])(?:day|d)\\s*(\\d+)");

    /** 「第2天怎么安排」「第二天有什么安排」——问某一天的明细（v1.51.0） */
    private static final Pattern DAY_INSIGHT = Pattern.compile(
            "第\\s*(" + NUM + ")\\s*天\\s*(?:的)?\\s*"
                    + "(?:安排|行程|计划|怎么玩|怎么安排|如何安排|去哪|玩什么|有什么|干点啥)");

    /** 「行程总览」「整体安排怎么样」——问整个行程的负荷分布（v1.51.0） */
    private static final Pattern OVERVIEW = Pattern.compile(
            "行程总览|总览|概览|整体安排|整体行程|整个行程|全程安排|行程怎么样|规划得怎么样|安排得怎么样");

    /** 「哪天最松」「哪天安排最少」——找负荷最低的一天（v1.51.0） */
    private static final Pattern LEAST_LOADED = Pattern.compile(
            "最松|最闲|最轻松|安排最少|活动最少|哪天.*(?:松|闲|轻松|少)");

    /** 这些是改稿词，不是提问：别把「把第二天安排改一下」答成日程介绍（v1.51.0） */
    private static final Pattern INSIGHT_EDIT_WORDS = Pattern.compile(
            "去掉|删除|移除|换成|替换|加上|添加|新增|改到|挪到|提前|推迟|延后|撤销|回滚|恢复到");

    /** 这些是负荷抱怨，不是"介绍安排"：留给 diagnose 链路算负荷给建议（v1.51.0） */
    private static final Pattern INSIGHT_DIAGNOSE_WORDS = Pattern.compile(
            "太赶|太满|太紧|太累|太密|赶不赶|合理吗|行不行");

    private static final Pattern ROUTE_FROM_TO = Pattern.compile(
            "从\\s*(.{1,30}?)\\s*(?:到|去|→|->)\\s*(.{1,30}?)(?=[，,。；;]|要|需|大概|大约|多久|多长时间|怎么|坐|打|开|骑|步行|$)");

    private static final Pattern ROUTE_TO = Pattern.compile(
            "(.{1,30}?)\\s*(?:到|去)\\s*(.{1,30}?)(?=打车|坐地铁|坐公交|步行|骑行|开车|驾车|多久|多长时间|怎么去|怎么走|要多久|$)");

    private static final Pattern VERSION_LIST_WORDS = Pattern.compile(
            "有哪些|列出|列表|历史|看看|查看|几个|多少版|所有版本");

    private static final Pattern VERSION_COMPARE_WORDS = Pattern.compile(
            "对比|比较|区别|差异|变化|不同|改了|改了什么|比一下|差在|哪里不一样");

    private static final Pattern VERSION_EDIT_WORDS = Pattern.compile(
            "回滚|恢复到|回到|切换到|删除版本");

    private static final Pattern TRANSPORT_WORD = Pattern.compile(
            "交通|打车|出租车|网约车|地铁|公交|步行|骑行|驾车|开车|怎么去|怎么走");

    private static final Pattern TRANSPORT_QUESTION = Pattern.compile(
            "多久|多长时间|耗时|用时|多远|多少分钟|多少公里|多少时间|要多久|怎么去|怎么走|总时长|合计|一共|总共|算一下|统计|多少钱|费用|花费");

    private static final List<String> ALL_MODES = List.of("drive", "transit", "walk", "bike");

    private final TripVersionRepository versionRepository;
    private final PlanMapClient planMapClient;
    private final JsonUtils jsonUtils;

    /**
     * 尝试用确定性能力回答一句提问。
     *
     * @return 命中时返回带 {@code reply} 的结果；不是这两类问题时返回 null，
     *         让调用方继续走 LLM 对话
     */
    public Map<String, Object> tryAnswer(Trip trip, String message,
                                         List<Map<String, Object>> activities, String city) {
        if (trip == null || message == null || message.isBlank()) {
            return null;
        }
        Map<String, Object> version = tryVersion(trip, message);
        if (version != null) {
            return version;
        }
        Map<String, Object> insight = tryInsight(message, activities);
        if (insight != null) {
            return insight;
        }
        return tryTransport(message, activities, city);
    }

    // ------------------------------------------------------------------ 日程问答（v1.51.0）

    /**
     * 日程类提问：某天怎么安排 / 整个行程总览 / 哪天最松。
     *
     * <p>这几类问题都能直接从当前 activities 算出来，交给 LLM 反而会
     * 把时间、数量说错（"第2天有 3 个景点"其实有 4 个）。放在交通问答
     * <b>之前</b>，但先让交通问题通过 —— 「整个行程的交通要多久」问的是
     * 交通，不是总览。
     */
    private Map<String, Object> tryInsight(String message, List<Map<String, Object>> activities) {
        if (TRANSPORT_WORD.matcher(message).find() && TRANSPORT_QUESTION.matcher(message).find()) {
            return null;
        }
        if (INSIGHT_EDIT_WORDS.matcher(message).find()) {
            return null;
        }
        if (INSIGHT_DIAGNOSE_WORDS.matcher(message).find()) {
            return null;
        }
        Matcher least = LEAST_LOADED.matcher(message);
        if (least.find()) {
            return leastLoadedDay(activities);
        }
        Matcher day = DAY_INSIGHT.matcher(message);
        if (day.find()) {
            return daySummary(numberOf(day.group(1)), activities);
        }
        if (OVERVIEW.matcher(message).find()) {
            return tripOverview(activities);
        }
        return null;
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private Map<String, Object> daySummary(int day, List<Map<String, Object>> activities) {
        List<Act> acts = toActs(activities).stream()
                .filter(a -> a.day() == day)
                .sorted(Comparator.comparingInt(Act::seq))
                .toList();
        Map<String, Object> out = base("day_summary");
        out.put("day", day);
        out.put("activityCount", acts.size());
        if (acts.isEmpty()) {
            out.put("visitMin", 0);
            out.put("travelMin", 0);
            out.put("reply", "第" + day + "天还没有安排活动。可以说「第" + day + "天加个西湖」让我补上。");
            return out;
        }

        Stats stats = stats(acts);
        out.put("visitMin", stats.visitMin());
        out.put("travelMin", stats.travelMin());
        List<Map<String, Object>> items = new ArrayList<>();
        StringBuilder sb = new StringBuilder("第").append(day).append("天共 ").append(acts.size())
                .append(" 项活动，游览约 ").append(durationText(stats.visitMin()));
        if (stats.travelMin() > 0) {
            sb.append("，交通约 ").append(durationText(stats.travelMin()));
        }
        sb.append("：");
        for (Act a : acts) {
            Map<String, Object> one = actDetail(a);
            items.add(one);
            sb.append("\n· ");
            if (!a.start().isBlank() && !a.end().isBlank()) {
                sb.append(a.start()).append("-").append(a.end()).append(" ");
            }
            sb.append(a.name());
            if (a.durationMin() > 0) {
                sb.append("（").append(durationText(a.durationMin())).append("）");
            }
        }
        out.put("activities", items);
        out.put("reply", sb.toString());
        return out;
    }

    private Map<String, Object> tripOverview(List<Map<String, Object>> activities) {
        List<Act> acts = toActs(activities);
        Map<String, Object> out = base("trip_overview");
        if (acts.isEmpty()) {
            out.put("dayCount", 0);
            out.put("activityCount", 0);
            out.put("visitMin", 0);
            out.put("travelMin", 0);
            out.put("days", List.of());
            out.put("reply", "当前行程还没有安排活动，暂时没有总览可看。");
            return out;
        }

        Stats total = stats(acts);
        Map<Integer, List<Act>> byDay = new TreeMap<>();
        acts.forEach(a -> byDay.computeIfAbsent(a.day(), k -> new ArrayList<>()).add(a));
        List<Map<String, Object>> days = new ArrayList<>();
        StringBuilder sb = new StringBuilder("整个行程 ").append(byDay.size()).append(" 天、")
                .append(total.count()).append(" 项活动，游览约 ")
                .append(durationText(total.visitMin()));
        if (total.travelMin() > 0) {
            sb.append("，交通约 ").append(durationText(total.travelMin()));
        }
        sb.append("：");
        for (Map.Entry<Integer, List<Act>> e : byDay.entrySet()) {
            Stats dayStat = stats(e.getValue());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("day", e.getKey());
            one.put("activityCount", dayStat.count());
            one.put("visitMin", dayStat.visitMin());
            one.put("travelMin", dayStat.travelMin());
            days.add(one);
            sb.append("\n· 第").append(e.getKey()).append("天：")
                    .append(dayStat.count()).append(" 项，游览 ")
                    .append(durationText(dayStat.visitMin()));
            if (dayStat.travelMin() > 0) {
                sb.append("，交通 ").append(durationText(dayStat.travelMin()));
            }
        }
        out.put("dayCount", byDay.size());
        out.put("activityCount", total.count());
        out.put("visitMin", total.visitMin());
        out.put("travelMin", total.travelMin());
        out.put("days", days);
        sb.append("\n想细看某一天，可以说「第2天怎么安排」。");
        out.put("reply", sb.toString());
        return out;
    }

    private Map<String, Object> leastLoadedDay(List<Map<String, Object>> activities) {
        List<Act> acts = toActs(activities);
        Map<String, Object> out = base("least_loaded_day");
        if (acts.isEmpty()) {
            out.put("reply", "当前行程还没有安排活动，暂时判断不了哪天最松。");
            return out;
        }

        Map<Integer, List<Act>> byDay = new TreeMap<>();
        acts.forEach(a -> byDay.computeIfAbsent(a.day(), k -> new ArrayList<>()).add(a));
        int bestDay = -1;
        Stats best = null;
        for (Map.Entry<Integer, List<Act>> e : byDay.entrySet()) {
            Stats stat = stats(e.getValue());
            int load = stat.visitMin() + stat.travelMin();
            if (best == null || load < best.visitMin() + best.travelMin()) {
                best = stat;
                bestDay = e.getKey();
            }
        }
        int load = best.visitMin() + best.travelMin();
        out.put("day", bestDay);
        out.put("activityCount", best.count());
        out.put("visitMin", best.visitMin());
        out.put("travelMin", best.travelMin());
        out.put("loadMin", load);

        StringBuilder sb = new StringBuilder("第").append(bestDay).append("天最松：")
                .append(best.count()).append(" 项活动，游览约 ")
                .append(durationText(best.visitMin()));
        if (best.travelMin() > 0) {
            sb.append("，交通约 ").append(durationText(best.travelMin()));
        }
        sb.append("，合计约 ").append(durationText(load)).append("。");
        if (byDay.size() > 1) {
            sb.append("想把别的天挪松一点，可以说「把故宫挪到第").append(bestDay).append("天」。");
        }
        out.put("reply", sb.toString());
        return out;
    }

    private static Map<String, Object> actDetail(Act a) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("name", a.name());
        one.put("type", a.type());
        one.put("start", a.start());
        one.put("end", a.end());
        one.put("durationMin", a.durationMin());
        one.put("travelMin", a.travelMin());
        one.put("mode", a.mode());
        return one;
    }

    // ------------------------------------------------------------------ 版本

    private Map<String, Object> tryVersion(Trip trip, String message) {
        boolean list = isVersionList(message);
        boolean compare = isVersionCompare(message);
        if (!list && !compare) {
            return null;
        }
        if (trip.getId() == null || trip.getId().isBlank()) {
            return null;
        }
        List<TripVersion> versions = loadVersions(trip.getId());
        return list ? versionList(versions) : versionCompare(versions, message);
    }

    private List<TripVersion> loadVersions(String tripId) {
        List<TripVersion> list = versionRepository.findByTripId(tripId, 0, VERSION_PAGE_SIZE);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
                .filter(v -> v != null && v.getVersionNum() != null)
                .sorted(Comparator.comparingInt(TripVersion::getVersionNum))
                .toList();
    }

    private static boolean isVersionList(String message) {
        return message.contains("版本") && VERSION_LIST_WORDS.matcher(message).find();
    }

    private static boolean isVersionCompare(String message) {
        boolean hasVersion = message.contains("版本") || VERSION_REF.matcher(message).find();
        if (!hasVersion) {
            return false;
        }
        if (VERSION_EDIT_WORDS.matcher(message).find()) {
            return false;
        }
        return VERSION_COMPARE_WORDS.matcher(message).find() || countVersionRefs(message) >= 2;
    }

    private static int countVersionRefs(String message) {
        int count = 0;
        Matcher m = VERSION_REF.matcher(message);
        while (m.find()) {
            count++;
        }
        return count;
    }

    private static List<Integer> versionRefs(String message) {
        List<Integer> refs = new ArrayList<>();
        Matcher m = VERSION_REF.matcher(message);
        while (m.find()) {
            for (int g = 1; g <= 3; g++) {
                if (m.group(g) != null) {
                    refs.add(numberOf(m.group(g)));
                    break;
                }
            }
        }
        return refs;
    }

    private Map<String, Object> versionList(List<TripVersion> versions) {
        Map<String, Object> out = base("version_list");
        out.put("canCompare", versions.size() >= 2);
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = versions.size() - 1; i >= 0; i--) {
            Map<String, Object> one = versionBrief(versions.get(i));
            one.put("latest", i == versions.size() - 1);
            list.add(one);
        }
        out.put("versions", list);

        if (versions.isEmpty()) {
            out.put("reply", "当前行程还没有版本记录。先规划或改一次行程，我就能帮你查版本了。");
            return out;
        }
        StringBuilder sb = new StringBuilder("当前行程共有 ").append(versions.size()).append(" 个版本：");
        int limit = Math.min(10, list.size());
        for (int i = 0; i < limit; i++) {
            Map<String, Object> v = list.get(i);
            sb.append("\n· v").append(v.get("versionNum"))
                    .append("（").append(v.get("statusText"));
            Object time = v.get("createdAt");
            if (time != null && !String.valueOf(time).isBlank()) {
                sb.append("，").append(time);
            }
            sb.append("，").append(v.get("activityCount")).append(" 项）");
            if (Boolean.TRUE.equals(v.get("latest"))) {
                sb.append(" 最新");
            }
        }
        if (versions.size() >= 2) {
            int right = versions.get(versions.size() - 1).getVersionNum();
            int left = versions.get(versions.size() - 2).getVersionNum();
            sb.append("\n想对比两版，可以说「对比 v").append(left).append(" 和 v").append(right).append("」。");
        } else {
            sb.append("\n至少要有两个版本才能对比。");
        }
        out.put("reply", sb.toString());
        return out;
    }

    private Map<String, Object> versionCompare(List<TripVersion> versions, String message) {
        if (versions.isEmpty()) {
            Map<String, Object> out = base("version_compare");
            out.put("canCompare", false);
            out.put("reply", "当前行程还没有版本记录，暂时没有可对比的内容。");
            return out;
        }

        List<Integer> refs = versionRefs(message);
        TripVersion left;
        TripVersion right;

        if (refs.size() >= 2) {
            left = byVersionNum(versions, refs.get(0));
            right = byVersionNum(versions, refs.get(1));
            if (left == null || right == null) {
                int missing = left == null ? refs.get(0) : refs.get(1);
                return versionNotFound(versions, missing);
            }
        } else if (refs.size() == 1) {
            int num = refs.get(0);
            TripVersion target = byVersionNum(versions, num);
            if (target == null) {
                return versionNotFound(versions, num);
            }
            left = previousVersion(versions, num);
            right = target;
            if (left == null) {
                right = nextVersion(versions, num);
                left = target;
                if (right == null) {
                    return onlyOneComparable(versions);
                }
            }
        } else {
            List<TripVersion> withActivities = versions.stream()
                    .filter(v -> !activitiesOf(v).isEmpty())
                    .toList();
            List<TripVersion> pick = withActivities.size() >= 2 ? withActivities : versions;
            if (pick.size() < 2) {
                return onlyOneComparable(versions);
            }
            left = pick.get(pick.size() - 2);
            right = pick.get(pick.size() - 1);
        }

        if (left.getVersionNum() > right.getVersionNum()) {
            TripVersion swap = left;
            left = right;
            right = swap;
        }
        if (left.getVersionNum().equals(right.getVersionNum())) {
            Map<String, Object> out = base("version_compare");
            out.put("canCompare", false);
            out.put("reply", "这两处指的是同一个版本 v" + left.getVersionNum() + "，换两个不同版本再对比吧。");
            return out;
        }
        return compareResult(left, right);
    }

    private Map<String, Object> versionNotFound(List<TripVersion> versions, int num) {
        Map<String, Object> out = base("version_compare");
        out.put("canCompare", false);
        String available = versions.stream()
                .map(v -> "v" + v.getVersionNum())
                .reduce((a, b) -> a + "、" + b)
                .orElse("无");
        out.put("reply", "没找到版本 v" + num + "。当前可用的版本是：" + available + "。");
        return out;
    }

    private Map<String, Object> onlyOneComparable(List<TripVersion> versions) {
        Map<String, Object> out = base("version_compare");
        out.put("canCompare", false);
        if (versions.size() == 1) {
            out.put("reply", "目前只有 v" + versions.get(0).getVersionNum()
                    + " 一个版本，至少需要两个版本才能对比。先改一次行程，我就能帮你比了。");
        } else {
            out.put("reply", "当前没有两个带活动内容的版本可对比。先改一次行程再试试。");
        }
        return out;
    }

    private Map<String, Object> compareResult(TripVersion leftVersion, TripVersion rightVersion) {
        List<Act> leftAll = toActs(activitiesOf(leftVersion));
        List<Act> rightAll = toActs(activitiesOf(rightVersion));
        Diff diff = diff(leftAll, rightAll);
        Stats leftStats = stats(leftAll);
        Stats rightStats = stats(rightAll);

        Map<String, Object> out = base("version_compare");
        out.put("canCompare", true);
        out.put("leftVersionNum", leftVersion.getVersionNum());
        out.put("rightVersionNum", rightVersion.getVersionNum());
        out.put("leftVersionId", leftVersion.getId());
        out.put("rightVersionId", rightVersion.getId());
        out.put("leftVersion", versionBrief(leftVersion));
        out.put("rightVersion", versionBrief(rightVersion));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("added", diff.added().size());
        summary.put("removed", diff.removed().size());
        summary.put("changed", diff.changed().size());
        summary.put("kept", diff.kept());
        summary.put("leftCount", leftStats.count());
        summary.put("rightCount", rightStats.count());
        summary.put("leftVisitMin", leftStats.visitMin());
        summary.put("rightVisitMin", rightStats.visitMin());
        summary.put("leftTravelMin", leftStats.travelMin());
        summary.put("rightTravelMin", rightStats.travelMin());
        out.put("summary", summary);
        out.put("added", diff.added().stream().map(AssistantInsightService::actBrief).toList());
        out.put("removed", diff.removed().stream().map(AssistantInsightService::actBrief).toList());
        out.put("changed", diff.changed());
        out.put("days", dayStats(leftAll, rightAll));
        out.put("reply", compareReply(leftVersion, rightVersion, diff, leftStats, rightStats));
        return out;
    }

    private Map<String, Object> versionBrief(TripVersion v) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("id", v.getId());
        one.put("versionNum", v.getVersionNum());
        one.put("status", v.getStatus());
        one.put("statusText", statusText(v.getStatus()));
        LocalDateTime createdAt = v.getCreatedAt();
        one.put("createdAt", createdAt == null ? null : VERSION_TIME.format(createdAt));
        one.put("feedback", v.getFeedback());
        one.put("activityCount", activitiesOf(v).size());
        return one;
    }

    private List<Map<String, Object>> activitiesOf(TripVersion version) {
        if (version == null || version.getActivities() == null || version.getActivities().isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = jsonUtils.fromJson(version.getActivities(), List.class);
            return list == null ? List.of() : list;
        } catch (Exception e) {
            log.warn("读取版本活动失败: versionId={}, err={}", version.getId(), e.toString());
            return List.of();
        }
    }

    private static TripVersion byVersionNum(List<TripVersion> versions, int num) {
        return versions.stream()
                .filter(v -> v.getVersionNum() != null && v.getVersionNum() == num)
                .findFirst()
                .orElse(null);
    }

    private static TripVersion previousVersion(List<TripVersion> versions, int num) {
        TripVersion best = null;
        for (TripVersion v : versions) {
            if (v.getVersionNum() != null && v.getVersionNum() < num
                    && (best == null || v.getVersionNum() > best.getVersionNum())) {
                best = v;
            }
        }
        return best;
    }

    private static TripVersion nextVersion(List<TripVersion> versions, int num) {
        TripVersion best = null;
        for (TripVersion v : versions) {
            if (v.getVersionNum() != null && v.getVersionNum() > num
                    && (best == null || v.getVersionNum() < best.getVersionNum())) {
                best = v;
            }
        }
        return best;
    }

    private static String statusText(String status) {
        if (status == null) {
            return "未知状态";
        }
        return switch (status) {
            case "completed" -> "已完成";
            case "planning" -> "规划中";
            case "draft" -> "草稿";
            case "failed" -> "失败";
            default -> status;
        };
    }

    // ------------------------------------------------------------------ 版本 diff

    private static Diff diff(List<Act> left, List<Act> right) {
        List<Act> remainingLeft = new ArrayList<>(left);
        List<Act> unmatchedRight = new ArrayList<>();
        List<Pair> pairs = new ArrayList<>();

        for (Act r : right) {
            int idx = findNameMatch(remainingLeft, r);
            if (idx >= 0) {
                pairs.add(new Pair(remainingLeft.remove(idx), r));
            } else {
                unmatchedRight.add(r);
            }
        }

        for (Act r : new ArrayList<>(unmatchedRight)) {
            if (!"meal".equals(r.type())) {
                continue;
            }
            int idx = findMealMatch(remainingLeft, r);
            if (idx >= 0) {
                pairs.add(new Pair(remainingLeft.remove(idx), r));
                unmatchedRight.remove(r);
            }
        }

        List<Map<String, Object>> changed = new ArrayList<>();
        int kept = 0;
        for (Pair pair : pairs) {
            List<String> changes = changesOf(pair.left(), pair.right());
            if (changes.isEmpty()) {
                kept++;
            } else {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", pair.right().name());
                one.put("day", pair.right().day());
                one.put("changes", changes);
                changed.add(one);
            }
        }
        return new Diff(unmatchedRight, remainingLeft, changed, kept);
    }

    private static int findNameMatch(List<Act> pool, Act target) {
        if (target.name() == null || target.name().isBlank()) {
            return -1;
        }
        int fallback = -1;
        for (int i = 0; i < pool.size(); i++) {
            Act a = pool.get(i);
            if (!a.name().equals(target.name())) {
                continue;
            }
            if (a.day() == target.day()) {
                return i;
            }
            if (fallback < 0) {
                fallback = i;
            }
        }
        return fallback;
    }

    private static int findMealMatch(List<Act> pool, Act target) {
        String slot = mealSlot(target);
        if (slot.isBlank()) {
            return -1;
        }
        for (int i = 0; i < pool.size(); i++) {
            Act a = pool.get(i);
            if (a.day() == target.day() && "meal".equals(a.type()) && slot.equals(mealSlot(a))) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> changesOf(Act left, Act right) {
        List<String> changes = new ArrayList<>();
        if (!left.name().equals(right.name())) {
            changes.add("换成" + right.name());
        }
        if (left.day() != right.day()) {
            changes.add("第" + left.day() + "天→第" + right.day() + "天");
        }
        if (!left.start().equals(right.start())) {
            changes.add("开始 " + dash(left.start()) + "→" + dash(right.start()));
        }
        if (!left.end().equals(right.end())) {
            changes.add("结束 " + dash(left.end()) + "→" + dash(right.end()));
        }
        if (left.durationMin() != right.durationMin()) {
            changes.add("时长 " + left.durationMin() + "→" + right.durationMin() + "分钟");
        }
        if (left.day() == right.day() && left.seq() != right.seq()) {
            changes.add("顺序 " + left.seq() + "→" + right.seq());
        }
        if (!left.mode().equals(right.mode()) || left.travelMin() != right.travelMin()) {
            changes.add("交通 " + modeText(left.mode()) + " " + left.travelMin() + "→"
                    + right.travelMin() + "分钟");
        }
        return changes;
    }

    private static Map<String, Object> actBrief(Act a) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("name", a.name());
        one.put("day", a.day());
        return one;
    }

    private static String compareReply(TripVersion leftVersion, TripVersion rightVersion,
                                       Diff diff, Stats leftStats, Stats rightStats) {
        StringBuilder sb = new StringBuilder();
        sb.append("对比 v").append(leftVersion.getVersionNum())
                .append(" → v").append(rightVersion.getVersionNum()).append("：");
        int changedCount = diff.added().size() + diff.removed().size() + diff.changed().size();
        if (changedCount == 0) {
            sb.append("两版安排完全一致，共 ").append(rightStats.count()).append(" 项活动。");
            return sb.toString();
        }
        sb.append("新增 ").append(diff.added().size())
                .append("、移除 ").append(diff.removed().size())
                .append("、调整 ").append(diff.changed().size())
                .append("、不变 ").append(diff.kept()).append("。");
        appendActs(sb, "新增", diff.added());
        appendActs(sb, "移除", diff.removed());
        if (!diff.changed().isEmpty()) {
            sb.append("\n· 调整：");
            int limit = Math.min(5, diff.changed().size());
            for (int i = 0; i < limit; i++) {
                Map<String, Object> c = diff.changed().get(i);
                if (i > 0) {
                    sb.append("；");
                }
                sb.append(c.get("name")).append("（")
                        .append(String.join("、", (List<String>) c.get("changes"))).append("）");
            }
            if (diff.changed().size() > limit) {
                sb.append(" 等").append(diff.changed().size()).append("项");
            }
        }
        sb.append("\n游览 ").append(durationText(leftStats.visitMin()))
                .append(" → ").append(durationText(rightStats.visitMin()));
        appendDelta(sb, rightStats.visitMin() - leftStats.visitMin());
        sb.append("；交通 ").append(durationText(leftStats.travelMin()))
                .append(" → ").append(durationText(rightStats.travelMin()));
        appendDelta(sb, rightStats.travelMin() - leftStats.travelMin());
        sb.append("。");
        return sb.toString();
    }

    private static void appendActs(StringBuilder sb, String label, List<Act> acts) {
        if (acts.isEmpty()) {
            return;
        }
        sb.append("\n· ").append(label).append("：");
        int limit = Math.min(4, acts.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("、");
            }
            Act a = acts.get(i);
            sb.append(a.name());
            if (a.day() > 0) {
                sb.append("（第").append(a.day()).append("天）");
            }
        }
        if (acts.size() > limit) {
            sb.append(" 等").append(acts.size()).append("项");
        }
    }

    private static void appendDelta(StringBuilder sb, int delta) {
        if (delta == 0) {
            return;
        }
        sb.append("（").append(delta > 0 ? "+" : "-").append(durationText(Math.abs(delta))).append("）");
    }

    private static List<Map<String, Object>> dayStats(List<Act> left, List<Act> right) {
        Set<Integer> days = new TreeSet<>();
        left.forEach(a -> days.add(a.day()));
        right.forEach(a -> days.add(a.day()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Integer day : days) {
            Stats l = stats(left.stream().filter(a -> a.day() == day).toList());
            Stats r = stats(right.stream().filter(a -> a.day() == day).toList());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("day", day);
            one.put("leftCount", l.count());
            one.put("rightCount", r.count());
            one.put("leftVisitMin", l.visitMin());
            one.put("rightVisitMin", r.visitMin());
            one.put("leftTravelMin", l.travelMin());
            one.put("rightTravelMin", r.travelMin());
            out.add(one);
        }
        return out;
    }

    private static Stats stats(List<Act> acts) {
        if (acts == null || acts.isEmpty()) {
            return new Stats(0, 0, 0);
        }
        Map<Integer, List<Act>> byDay = new TreeMap<>();
        for (Act a : acts) {
            byDay.computeIfAbsent(a.day(), k -> new ArrayList<>()).add(a);
        }
        int visit = 0;
        int travel = 0;
        for (List<Act> day : byDay.values()) {
            for (int i = 0; i < day.size(); i++) {
                visit += day.get(i).durationMin();
                if (i < day.size() - 1) {
                    travel += day.get(i).travelMin();
                }
            }
        }
        return new Stats(visit, travel, acts.size());
    }

    private static List<Act> toActs(List<Map<String, Object>> raw) {
        List<Act> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (Map<String, Object> one : raw) {
            if (one == null) {
                continue;
            }
            String name = text(first(one, "poi_name", "poiName", "name")).replaceAll("\\s+", "");
            String type = text(first(one, "activity_type", "activityType", "type"));
            int day = intOf(first(one, "day"), 1);
            int seq = intOf(first(one, "seq"), 0);
            int duration = intOf(first(one, "duration_min", "durationMin", "duration"), 0);
            int travel = intOf(first(one, "travel_duration_min", "travelTimeMin", "travelDurationMin"), 0);
            String start = clockOf(first(one, "scheduled_start", "scheduledStart", "startTime"));
            String end = clockOf(first(one, "scheduled_end", "scheduledEnd", "endTime"));
            String mode = text(first(one, "transport_mode", "transportMode", "transportToNext"));
            double distanceKm = doubleOf(first(one, "travel_distance_km", "travelDistanceKm"), 0);
            Double lat = nullableDouble(first(one, "lat"));
            Double lng = nullableDouble(first(one, "lng"));
            out.add(new Act(name, type, day, seq, duration, travel, start, end, mode, distanceKm, lat, lng));
        }
        return out;
    }

    private static String mealSlot(Act a) {
        if (!"meal".equals(a.type())) {
            return "";
        }
        String name = a.name();
        if (name.contains("早餐")) {
            return "breakfast";
        }
        if (name.contains("午餐")) {
            return "lunch";
        }
        if (name.contains("晚餐")) {
            return "dinner";
        }
        if (name.contains("下午茶")) {
            return "afternoonTea";
        }
        if (name.contains("夜宵") || name.contains("宵夜")) {
            return "lateNight";
        }
        String start = a.start();
        if (start.isBlank()) {
            return "snack";
        }
        int minute = minuteOf(start);
        if (minute < 10 * 60 + 30) {
            return "breakfast";
        }
        if (minute < 14 * 60 + 30) {
            return "lunch";
        }
        if (minute >= 16 * 60 + 30) {
            return "dinner";
        }
        return "snack";
    }

    // ------------------------------------------------------------------ 交通

    private Map<String, Object> tryTransport(String message, List<Map<String, Object>> activities,
                                             String city) {
        if (!TRANSPORT_WORD.matcher(message).find() || !TRANSPORT_QUESTION.matcher(message).find()) {
            return null;
        }
        String[] pair = extractPair(message);
        Integer day = extractDay(message);
        if (pair != null) {
            return routeAnswer(pair[0], pair[1], day, message, activities, city);
        }
        if (day != null) {
            return dayTransport(day, activities);
        }
        return tripTransport(activities);
    }

    private static Integer extractDay(String message) {
        Matcher m = DAY_REF.matcher(message);
        while (m.find()) {
            for (int g = 1; g <= 2; g++) {
                if (m.group(g) != null) {
                    return numberOf(m.group(g));
                }
            }
        }
        return null;
    }

    private static String[] extractPair(String message) {
        Matcher fromTo = ROUTE_FROM_TO.matcher(message);
        if (fromTo.find()) {
            String from = cleanName(fromTo.group(1));
            String to = cleanName(fromTo.group(2));
            if (!from.isBlank() && !to.isBlank()) {
                return new String[]{from, to};
            }
        }
        Matcher to = ROUTE_TO.matcher(message);
        if (to.find()) {
            String from = cleanName(to.group(1));
            String dest = cleanName(to.group(2));
            if (!from.isBlank() && !dest.isBlank()) {
                return new String[]{from, dest};
            }
        }
        return null;
    }

    private static String cleanName(String raw) {
        String name = raw == null ? "" : raw.trim();
        name = name.replaceFirst("^(?:第\\s*\\d+\\s*天|今天|明天|后天)\\s*", "");
        name = name.replaceFirst("^从\\s*", "");
        name = name.replaceFirst("(?:的)?(?:交通|打车|坐地铁|坐公交|步行|骑行|开车|驾车|要|需|大概|大约|多久|多长时间|怎么去|怎么走|多少钱|费用)+$", "");
        name = name.replaceAll("^[\\s\"'“”‘’《》]+|[\\s\"'“”‘’《》]+$", "");
        return name.trim();
    }

    private Map<String, Object> dayTransport(int day, List<Map<String, Object>> activities) {
        List<Act> dayActs = toActs(activities).stream()
                .filter(a -> a.day() == day)
                .sorted(Comparator.comparingInt(Act::seq))
                .toList();
        Map<String, Object> transport = buildTransport(dayActs);
        transport.put("scope", "day");
        transport.put("day", day);

        Map<String, Object> out = base("transport");
        out.put("transport", transport);
        out.put("reply", transportReply(dayActs, transport, "第" + day + "天"));
        return out;
    }

    private Map<String, Object> tripTransport(List<Map<String, Object>> activities) {
        List<Act> acts = toActs(activities);
        Stats stats = stats(acts);
        Map<String, Object> transport = new LinkedHashMap<>();
        transport.put("scope", "trip");
        transport.put("totalMin", stats.travelMin());
        transport.put("visitMin", stats.visitMin());
        transport.put("activityCount", stats.count());

        Map<Integer, List<Act>> byDay = new TreeMap<>();
        acts.forEach(a -> byDay.computeIfAbsent(a.day(), k -> new ArrayList<>()).add(a));
        List<Map<String, Object>> days = new ArrayList<>();
        for (Map.Entry<Integer, List<Act>> e : byDay.entrySet()) {
            Stats dayStat = stats(e.getValue());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("day", e.getKey());
            one.put("travelMin", dayStat.travelMin());
            one.put("visitMin", dayStat.visitMin());
            one.put("activityCount", dayStat.count());
            days.add(one);
        }
        transport.put("days", days);

        Map<String, Object> out = base("transport");
        out.put("transport", transport);
        if (stats.travelMin() <= 0) {
            out.put("reply", "整个行程共有 " + stats.count()
                    + " 项活动，但行程里还没有记录交通耗时。可以让我先重算路线，或问「第2天交通要多久」。");
        } else {
            StringBuilder sb = new StringBuilder("整个行程共有 ").append(stats.count())
                    .append(" 项活动，交通合计约 ").append(durationText(stats.travelMin()))
                    .append("，游览约 ").append(durationText(stats.visitMin())).append("。");
            for (Map<String, Object> d : days) {
                sb.append("\n· 第").append(d.get("day")).append("天：交通 ")
                        .append(durationText((Integer) d.get("travelMin"))).append("，")
                        .append(d.get("activityCount")).append(" 项活动");
            }
            sb.append("\n想细看某一天，可以说「第2天交通要多久」。");
            out.put("reply", sb.toString());
        }
        return out;
    }

    private static Map<String, Object> buildTransport(List<Act> acts) {
        int total = 0;
        double distance = 0;
        boolean estimated = false;
        List<Map<String, Object>> legs = new ArrayList<>();
        for (int i = 0; i < acts.size() - 1; i++) {
            Act from = acts.get(i);
            Act to = acts.get(i + 1);
            int minutes = from.travelMin();
            boolean legEstimated = false;
            if (minutes <= 0 && from.lat() != null && from.lng() != null
                    && to.lat() != null && to.lng() != null) {
                minutes = estimateMinutes(GeoUtils.distanceKm(
                        from.lat(), from.lng(), to.lat(), to.lng()), from.mode());
                legEstimated = true;
            }
            if (minutes <= 0) {
                continue;
            }
            double km = from.distanceKm();
            if (km <= 0 && from.lat() != null && from.lng() != null
                    && to.lat() != null && to.lng() != null) {
                km = round1(GeoUtils.distanceKm(from.lat(), from.lng(), to.lat(), to.lng()) * 1.35);
            }
            Map<String, Object> leg = new LinkedHashMap<>();
            leg.put("from", from.name());
            leg.put("to", to.name());
            leg.put("mode", from.mode());
            leg.put("modeText", modeText(from.mode()));
            leg.put("durationMin", minutes);
            leg.put("distanceKm", round1(km));
            leg.put("estimated", legEstimated);
            legs.add(leg);
            total += minutes;
            distance += km;
            estimated |= legEstimated;
        }
        Map<String, Object> transport = new LinkedHashMap<>();
        transport.put("totalMin", total);
        transport.put("distanceKm", round1(distance));
        transport.put("legs", legs);
        transport.put("estimated", estimated);
        return transport;
    }

    private static String transportReply(List<Act> acts, Map<String, Object> transport, String scope) {
        int total = (Integer) transport.get("totalMin");
        List<Map<String, Object>> legs = (List<Map<String, Object>>) transport.get("legs");
        if (legs.isEmpty()) {
            if (acts.isEmpty()) {
                return scope + "还没有安排活动。";
            }
            return scope + "有 " + acts.size()
                    + " 项活动，但行程里还没有记录交通耗时。可以让我先重算路线，或问「从A到B打车多久」。";
        }
        StringBuilder sb = new StringBuilder(scope).append("共 ").append(legs.size())
                .append(" 段交通，合计约 ").append(durationText(total));
        double distance = (Double) transport.get("distanceKm");
        if (distance > 0) {
            sb.append("、").append(distance).append(" km");
        }
        sb.append("：");
        for (Map<String, Object> leg : legs) {
            sb.append("\n· ").append(leg.get("from")).append(" → ").append(leg.get("to"))
                    .append("：").append(leg.get("modeText")).append(" ")
                    .append(leg.get("durationMin")).append(" 分钟");
            double km = (Double) leg.get("distanceKm");
            if (km > 0) {
                sb.append("（").append(km).append(" km");
                if (Boolean.TRUE.equals(leg.get("estimated"))) {
                    sb.append("，估算");
                }
                sb.append("）");
            } else if (Boolean.TRUE.equals(leg.get("estimated"))) {
                sb.append("（估算）");
            }
        }
        return sb.toString();
    }

    private Map<String, Object> routeAnswer(String fromName, String toName, Integer day,
                                            String message, List<Map<String, Object>> activities,
                                            String city) {
        double[] from = resolveCoord(fromName, day, activities, city);
        double[] to = resolveCoord(toName, day, activities, city);
        if (from == null || to == null) {
            Map<String, Object> out = base("transport");
            out.put("reply", "没能定位「" + (from == null ? fromName : toName)
                    + "」。换成行程里的地点名（比如「西湖」）再试试。");
            return out;
        }

        double straightKm = GeoUtils.distanceKm(from[0], from[1], to[0], to[1]);
        Set<String> modes = modesOf(message);
        List<Map<String, Object>> results = new ArrayList<>();
        boolean anyEstimated = false;
        for (String mode : modes) {
            Map<String, Object> one = routeOnce(from, to, straightKm, mode, city);
            if (one != null) {
                results.add(one);
                anyEstimated |= Boolean.TRUE.equals(one.get("estimated"));
            }
        }

        Map<String, Object> transport = new LinkedHashMap<>();
        transport.put("scope", "route");
        transport.put("from", fromName);
        transport.put("to", toName);
        transport.put("distanceKm", round1(straightKm));
        transport.put("modes", results);
        transport.put("estimated", anyEstimated);

        Map<String, Object> out = base("transport");
        out.put("transport", transport);
        out.put("reply", routeReply(fromName, toName, straightKm, results, anyEstimated, message));
        return out;
    }

    private static Set<String> modesOf(String message) {
        Set<String> modes = new LinkedHashSet<>();
        if (message.contains("打车") || message.contains("出租车") || message.contains("网约车")
                || message.contains("开车") || message.contains("驾车")) {
            modes.add("drive");
        }
        if (message.contains("地铁") || message.contains("公交") || message.contains("公共交通")) {
            modes.add("transit");
        }
        if (message.contains("步行") || message.contains("走路")) {
            modes.add("walk");
        }
        if (message.contains("骑行") || message.contains("自行车")) {
            modes.add("bike");
        }
        if (modes.isEmpty()) {
            modes.addAll(ALL_MODES);
        }
        return modes;
    }

    private Map<String, Object> routeOnce(double[] from, double[] to, double straightKm,
                                          String mode, String city) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("originLat", from[0]);
            body.put("originLng", from[1]);
            body.put("destLat", to[0]);
            body.put("destLng", to[1]);
            body.put("mode", mode);
            if (city != null && !city.isBlank()) {
                body.put("city", city);
            }
            ApiResponse<Map<String, Object>> resp = planMapClient.route(body);
            Map<String, Object> data = resp == null ? null : resp.getData();
            if (data != null && Boolean.TRUE.equals(data.get("success"))) {
                int durationSec = intOf(data.get("duration"), 0);
                double distanceM = doubleOf(data.get("distance"), 0);
                if (durationSec > 0 && distanceM > 0) {
                    Map<String, Object> one = modeResult(mode, (int) Math.ceil(durationSec / 60.0),
                            round1(distanceM / 1000.0), doubleOf(data.get("cost"), 0), false);
                    return one;
                }
            }
            log.debug("路线接口未返回有效结果，使用估算: {} -> {}, mode={}", from, to, mode);
        } catch (Exception e) {
            log.warn("路线计算失败，使用估算: mode={}, err={}", mode, e.toString());
        }
        Map<String, Object> one = modeResult(mode, estimateMinutes(straightKm, mode),
                round1(straightKm * 1.35), 0, true);
        return one;
    }

    private static Map<String, Object> modeResult(String mode, int durationMin, double distanceKm,
                                                  double cost, boolean estimated) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("mode", mode);
        one.put("label", modeText(mode));
        one.put("durationMin", durationMin);
        one.put("distanceKm", distanceKm);
        if (cost > 0) {
            one.put("cost", round1(cost));
        }
        one.put("estimated", estimated);
        return one;
    }

    private static String routeReply(String fromName, String toName, double straightKm,
                                     List<Map<String, Object>> results, boolean anyEstimated,
                                     String message) {
        String header = "从 " + fromName + " 到 " + toName + "（直线约 " + round1(straightKm) + " km）";
        if (results.isEmpty()) {
            return header + "暂时算不出路线，稍后再试试。";
        }
        boolean allModesEstimated = !results.isEmpty()
                && results.stream().allMatch(one -> Boolean.TRUE.equals(one.get("estimated")));
        if (allModesEstimated) {
            header += "，地图服务暂时不可用，以下是估算";
        } else if (anyEstimated) {
            header += "，部分方式地图服务不可用，已标注估算";
        }
        header += "：";
        StringBuilder sb = new StringBuilder(header);
        for (Map<String, Object> one : results) {
            String label = labelFor(one.get("mode"), message);
            sb.append("\n· ").append(label).append("约 ").append(one.get("durationMin")).append(" 分钟");
            double km = (Double) one.get("distanceKm");
            if (km > 0) {
                sb.append("（").append(km).append(" km");
                Object cost = one.get("cost");
                if (cost instanceof Number n && n.doubleValue() > 0) {
                    sb.append("，约 ¥").append(n.doubleValue());
                }
                if (Boolean.TRUE.equals(one.get("estimated"))) {
                    sb.append("，估算");
                }
                sb.append("）");
            }
        }
        return sb.toString();
    }

    private static String labelFor(Object mode, String message) {
        String m = text(mode);
        if ("drive".equals(m) && message.contains("打车")) {
            return "打车";
        }
        return modeText(m);
    }

    private double[] resolveCoord(String name, Integer day, List<Map<String, Object>> activities,
                                  String city) {
        Act matched = findActivity(name, day, activities);
        if (matched != null && matched.lat() != null && matched.lng() != null) {
            return new double[]{matched.lat(), matched.lng()};
        }
        return geocode(name, city);
    }

    private static Act findActivity(String name, Integer day, List<Map<String, Object>> activities) {
        String target = name == null ? "" : name.replaceAll("\\s+", "");
        if (target.isBlank()) {
            return null;
        }
        List<Act> acts = toActs(activities);
        Act contains = null;
        for (Act a : acts) {
            if (day != null && a.day() != day) {
                continue;
            }
            if (a.name().equals(target)) {
                return a;
            }
            if (contains == null && !a.name().isBlank()
                    && (a.name().contains(target) || target.contains(a.name()))) {
                contains = a;
            }
        }
        if (contains != null) {
            return contains;
        }
        for (Act a : acts) {
            if (a.name().equals(target)) {
                return a;
            }
            if (!a.name().isBlank() && (a.name().contains(target) || target.contains(a.name()))) {
                return a;
            }
        }
        return null;
    }

    private double[] geocode(String name, String city) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", name);
            if (city != null && !city.isBlank()) {
                body.put("city", city);
            }
            body.put("source", "amap");
            ApiResponse<Map<String, Object>> resp = planMapClient.geocode(body);
            Map<String, Object> data = resp == null ? null : resp.getData();
            if (data != null) {
                Double lat = nullableDouble(data.get("lat"));
                Double lng = nullableDouble(data.get("lng"));
                if (lat != null && lng != null) {
                    return new double[]{lat, lng};
                }
            }
        } catch (Exception e) {
            log.warn("地理编码失败: name={}, city={}, err={}", name, city, e.toString());
        }
        return null;
    }

    private static int estimateMinutes(double straightKm, String mode) {
        double roadKm = Math.max(0.2, straightKm * 1.35);
        double speed = switch (mode == null ? "" : mode) {
            case "walk" -> 4.5;
            case "bike" -> 15;
            case "transit" -> 18;
            default -> 25;
        };
        return Math.max(3, (int) Math.ceil(roadKm / speed * 60));
    }

    // ------------------------------------------------------------------ 通用

    private static Map<String, Object> base(String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("chat", true);
        return out;
    }

    private static Object first(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int numberOf(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.matches("\\d+")) {
            return Integer.parseInt(s);
        }
        int total = 0;
        int current = 0;
        for (char c : s.toCharArray()) {
            if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else {
                current = switch (c) {
                    case '一' -> 1;
                    case '二', '两' -> 2;
                    case '三' -> 3;
                    case '四' -> 4;
                    case '五' -> 5;
                    case '六' -> 6;
                    case '七' -> 7;
                    case '八' -> 8;
                    case '九' -> 9;
                    default -> current;
                };
            }
        }
        return total + current;
    }

    private static int intOf(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double doubleOf(Object value, double fallback) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Double nullableDouble(Object value) {
        if (value == null) {
            return null;
        }
        try {
            double d = value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value).trim());
            return Double.isFinite(d) && d != 0 ? d : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String clockOf(Object value) {
        String s = text(value);
        if (s.isBlank()) {
            return "";
        }
        Matcher m = Pattern.compile("(\\d{1,2}):(\\d{2})").matcher(s);
        if (m.find()) {
            return String.format("%02d:%02d", Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
        }
        return s;
    }

    private static int minuteOf(String clock) {
        Matcher m = Pattern.compile("(\\d{1,2}):(\\d{2})").matcher(clock);
        if (m.find()) {
            return Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
        }
        return 12 * 60;
    }

    private static String modeText(String mode) {
        if (mode == null || mode.isBlank()) {
            return "交通";
        }
        return switch (mode) {
            case "walk" -> "步行";
            case "bike" -> "骑行";
            case "transit" -> "公交/地铁";
            case "drive" -> "打车/驾车";
            default -> mode;
        };
    }

    private static String durationText(int min) {
        int m = Math.max(0, min);
        if (m == 0) {
            return "0分钟";
        }
        int hours = m / 60;
        int rest = m % 60;
        if (hours == 0) {
            return rest + "分钟";
        }
        return rest == 0 ? hours + "小时" : hours + "小时" + rest + "分钟";
    }

    private static String dash(String value) {
        return value == null || value.isBlank() ? "未定" : value;
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private record Act(String name, String type, int day, int seq, int durationMin, int travelMin,
                       String start, String end, String mode, double distanceKm, Double lat, Double lng) {
    }

    private record Stats(int visitMin, int travelMin, int count) {
    }

    private record Pair(Act left, Act right) {
    }

    private record Diff(List<Act> added, List<Act> removed, List<Map<String, Object>> changed, int kept) {
    }
}
