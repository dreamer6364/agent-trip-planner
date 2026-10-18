package com.tripplanner.plan.service;

import com.tripplanner.common.util.NameNormalizer;
import com.tripplanner.common.util.PlacePhraseRules;
import com.tripplanner.plan.agent.clarify.ClarifySupport;
import com.tripplanner.plan.dto.request.PlaceRecommendRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按"类别/需求"推荐真实地点（v1.42.0 功能 2A）。
 *
 * <h3>为什么需要它</h3>
 * 用户说「加个咖啡馆」「第二天加个安静的地方」「把故宫换成别的博物馆」时给的是需求，
 * 不是地名。v1.41.x 把它当地名直接写进行程，行程里就出现「咖啡馆」「安静的地方」
 * 这种没有坐标、没有营业时间的假活动。这里负责把需求换成一批<b>真实候选</b>。
 *
 * <h3>三级兜底：每一级都可能空手而归</h3>
 * <ol>
 *   <li>类别关键词 → 高德关键词搜索（最准，带坐标与评分）</li>
 *   <li>该城多元热门（用户没说清偏好时，如「安静的地方」抽不出类别）</li>
 *   <li>内置地标表（高德超时/无 key 时的离线兜底，只有名字）</li>
 * </ol>
 * 高德接口有 3 秒超时降级，返回空列表是<b>常态而非异常</b>，所以第 2、3 级不是
 * "锦上添花"，而是这个功能能不能用的分界线。
 *
 * <h3>失败也要给得出东西</h3>
 * 三级都空时才返回空候选 + notice，由上游如实告诉用户"没找到，你可以直接说名字"，
 * 而不是把用户原话当地名塞进行程。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlaceRecommendService {

    private final PoiSearchService poiSearchService;

    private static final int DEFAULT_LIMIT = 5;
    private static final int MAX_LIMIT = 10;
    /** 每级多取一些：过滤掉"行程里已有"之后才够limit条 */
    private static final int OVER_FETCH = 3;

    /**
     * 推荐候选。
     *
     * @return {@code {city, query, keyword, source, candidates, notice}}；
     *         candidates 每项含 name/type/address/rating/lat/lng/source
     */
    public Map<String, Object> recommend(PlaceRecommendRequest req) {
        String city = req.getCity() == null ? null : req.getCity().trim();
        String query = req.getQuery() == null ? "" : req.getQuery().trim();
        int limit = clampLimit(req.getLimit());
        Set<String> excluded = excludeKeys(req.getExclude());

        // 只从原话里抽<b>类别词</b>。不要把整句需求（"第二天加个安静的地方"）当关键词：
        // 那样既搜不出东西，还会让下面"没太听出具体偏好"的提示失效
        final String keyword = PlacePhraseRules.searchKeyword(query);

        LinkedHashSet<String> seen = new LinkedHashSet<>(excluded);
        List<Map<String, Object>> picked = new ArrayList<>();
        String source = null;
        String notice = null;

        // ---- 第一级：类别关键词 ----
        // 必须走 searchByCategory（高德大类 types 直查）：searchByKeyword 是给
        // 专有地名设计的模糊检索，召回不足时会拿「美」这种单字去查全城再用编辑距离
        // 放行 —— 用户要美食，卡片全是「美骆护肤造型」「美廉美超市」（线上真出过）
        if (keyword != null && !keyword.isBlank()) {
            List<Map<String, Object>> hits = safeSearch(() -> poiSearchService.searchByCategory(keyword, city, limit + OVER_FETCH), "类别检索");
            take(hits, picked, seen, limit, "amap");
            if (!picked.isEmpty()) {
                source = "amap";
            }
        }

        // ---- 第二级：该城多元热门（抽不出类别，或关键词搜索召回不足） ----
        if (picked.size() < limit) {
            List<Map<String, Object>> diverse = safeSearch(() -> poiSearchService.searchCityDiverse(city, limit + OVER_FETCH), "城市多元检索");
            int before = picked.size();
            take(diverse, picked, seen, limit, "amap");
            if (picked.size() > before) {
                if (source == null) {
                    source = "amap";
                }
                // 如实说清"这些不是照着你的偏好挑的"：用户要咖啡馆却给了天坛，
                // 不说明白就是误导
                notice = keyword == null
                        ? "没太听出具体偏好，先给你这些当地去处"
                        : "没找到正好对得上的，先给你这些当地去处";
            }
        }

        // ---- 第三级：内置地标（离线兜底，只有名字没有坐标） ----
        if (picked.isEmpty()) {
            List<Map<String, Object>> builtin = new ArrayList<>();
            for (String name : ClarifySupport.builtinLandmarks(city)) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", name);
                one.put("type", "景点");
                one.put("source", "builtin");
                builtin.add(one);
            }
            take(builtin, picked, seen, limit, "builtin");
            if (!picked.isEmpty()) {
                source = "builtin";
                notice = "在线检索暂时不可用，先用这些常去处所顶上";
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("city", city);
        out.put("query", query);
        out.put("keyword", keyword);
        out.put("source", source);
        out.put("candidates", picked);
        if (picked.isEmpty()) {
            out.put("notice", "这个城市暂时没找到合适的地方，你可以直接说出想去的名字");
        } else if (notice != null) {
            out.put("notice", notice);
        }
        log.info("地点推荐完成: city={}, query={}, keyword={}, source={}, 候选 {} 条",
                city, query, keyword, source, picked.size());
        return out;
    }

    /** 把检索结果装进 picked：去重、排除行程已有、凑够 limit 为止 */
    private void take(List<Map<String, Object>> hits, List<Map<String, Object>> picked,
                      LinkedHashSet<String> seen, int limit, String sourceTag) {
        if (hits == null) {
            return;
        }
        for (Map<String, Object> hit : hits) {
            if (picked.size() >= limit) {
                return;
            }
            Object nameObj = hit.get("name");
            if (nameObj == null || String.valueOf(nameObj).isBlank()) {
                continue;
            }
            String name = String.valueOf(nameObj).trim();
            String key = NameNormalizer.normalizeName(name);
            if (key.isEmpty() || !seen.add(key)) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", name);
            one.put("type", strOr(hit.get("type"), "景点"));
            one.put("address", strOr(hit.get("address"), null));
            one.put("rating", hit.get("rating"));
            one.put("lat", hit.get("lat"));
            one.put("lng", hit.get("lng"));
            one.put("durationMin", hit.get("preferredDurationMin"));
            one.put("source", sourceTag);
            picked.add(one);
        }
    }

    /** 检索失败一律当空结果：推荐拿不到候选不该让整个改稿流程挂掉 */
    private List<Map<String, Object>> safeSearch(java.util.function.Supplier<List<Map<String, Object>>> supplier, String what) {
        try {
            List<Map<String, Object>> r = supplier.get();
            return r == null ? List.of() : r;
        } catch (Exception e) {
            log.warn("地点推荐{}失败，按空结果处理: {}", what, e.toString());
            return List.of();
        }
    }

    private static Set<String> excludeKeys(List<String> exclude) {
        Set<String> keys = new LinkedHashSet<>();
        if (exclude == null) {
            return keys;
        }
        for (String name : exclude) {
            String key = NameNormalizer.normalizeName(name);
            if (!key.isEmpty()) {
                keys.add(key);
            }
        }
        return keys;
    }

    private static String strOr(Object v, String fallback) {
        return v == null ? fallback : String.valueOf(v);
    }

    private static int clampLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }
}
