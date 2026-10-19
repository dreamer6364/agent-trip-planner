package com.tripplanner.trip.service;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.model.ActivityAlternative;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.security.AccessGuards;
import com.tripplanner.common.util.DayFitRules;
import com.tripplanner.common.util.DayLoadRules;
import com.tripplanner.common.util.GeoUtils;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.common.util.PlacePhraseRules;
import com.tripplanner.common.util.TransportModeRules;
import com.tripplanner.trip.client.PlanMapClient;
import com.tripplanner.trip.dto.request.GetAlternativesRequest;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.dto.request.ReplaceActivityRequest;
import com.tripplanner.trip.dto.response.AlternativesResponse;
import com.tripplanner.trip.entity.Activity;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 景点备选项服务
 * 提供景点推荐和替换功能；替换后按真实坐标/路网重算邻接段距离与时长
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlternativeService {

    private final TripRepository tripRepository;
    private final TripVersionRepository versionRepository;
    private final ActivityRepository activityRepository;
    private final JsonUtils jsonUtils;
    private final SloganService sloganService;
    private final PlanMapClient planMapClient;

    /** 热门景点静态坐标 [lat, lng]，地理编码失败时的兜底 */
    private static final Map<String, double[]> PLACE_COORDS = new HashMap<>();
    static {
        put("西湖", 30.2480, 120.1480);
        put("灵隐寺", 30.2410, 120.1010);
        put("河坊街", 30.2420, 120.1690);
        put("雷峰塔", 30.2320, 120.1490);
        put("龙井村", 30.2290, 120.1180);
        put("断桥", 30.2600, 120.1520);
        put("西溪湿地", 30.2680, 120.0700);
        put("宋城", 30.1990, 120.1050);
        put("九溪烟树", 30.2100, 120.1200);
        put("故宫", 39.9163, 116.3972);
        put("天安门广场", 39.9087, 116.3975);
        put("颐和园", 39.9990, 116.2755);
        put("天坛", 39.8822, 116.4066);
        put("南锣鼓巷", 39.9370, 116.4030);
        put("什刹海", 39.9400, 116.3830);
        put("圆明园", 40.0080, 116.3000);
        put("北海公园", 39.9250, 116.3890);
        put("雍和宫", 39.9470, 116.4170);
        put("外滩", 31.2400, 121.4900);
        put("东方明珠", 31.2397, 121.4998);
        put("豫园", 31.2270, 121.4920);
        put("南京路", 31.2340, 121.4740);
        put("宽窄巷子", 30.6690, 104.0550);
        put("锦里", 30.6420, 104.0440);
        put("武侯祠", 30.6440, 104.0470);
        put("大熊猫基地", 30.7350, 104.1460);
        put("杜甫草堂", 30.6590, 104.0300);
        put("春熙路", 30.6530, 104.0810);
        put("兵马俑", 34.3840, 109.2780);
        put("大雁塔", 34.2180, 108.9640);
        put("回民街", 34.2610, 108.9400);
        put("城墙", 34.2600, 108.9420);
        put("钟楼", 34.2610, 108.9420);
        put("鼓浪屿", 24.4450, 118.0650);
        put("中山陵", 32.0580, 118.8520);
        put("夫子庙", 32.0210, 118.7880);
        put("洪崖洞", 29.5660, 106.5790);
        put("解放碑", 29.5570, 106.5770);
        put("岳麓山", 28.1870, 112.9430);
        put("橘子洲", 28.1930, 112.9580);
        put("楼外楼", 30.2485, 120.1425);
        put("知味观", 30.2470, 120.1640);
        put("新白鹿", 30.2560, 120.1620);
        put("外婆家", 30.2430, 120.1570);
        put("全聚德", 39.9090, 116.4050);
        put("南京大牌档", 32.0400, 118.7900);
        put("弄堂里", 30.2450, 120.1700);
        put("杭州酒家", 30.2455, 120.1665);
        put("奎元馆", 30.2458, 120.1668);
        put("知味观·味庄", 30.2470, 120.1640);
    }

    private static void put(String name, double lat, double lng) {
        PLACE_COORDS.put(name, new double[]{lat, lng});
    }

    // 景点类型相似度映射
    private static final Map<String, List<String>> TYPE_SIMILARITY = Map.of(
            "scenic", List.of("scenic", "park", "temple"),
            "museum", List.of("museum", "exhibition"),
            "park", List.of("park", "scenic", "nature"),
            "temple", List.of("temple", "scenic", "culture"),
            "shopping", List.of("shopping", "market", "street"),
            "restaurant", List.of("restaurant", "food", "cafe")
    );

    // 城市热门景点数据库（用于推荐）
    private static final Map<String, List<Map<String, Object>>> CITY_ATTRACTIONS;
    static {
        CITY_ATTRACTIONS = new HashMap<>();
        CITY_ATTRACTIONS.put("北京", List.of(
                Map.of("name", "故宫", "type", "scenic", "duration", 240, "rating", 4.9),
                Map.of("name", "天安门广场", "type", "scenic", "duration", 60, "rating", 4.8),
                Map.of("name", "颐和园", "type", "scenic", "duration", 180, "rating", 4.8),
                Map.of("name", "天坛", "type", "temple", "duration", 120, "rating", 4.7),
                Map.of("name", "圆明园", "type", "scenic", "duration", 150, "rating", 4.6),
                Map.of("name", "南锣鼓巷", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "王府井", "type", "shopping", "duration", 120, "rating", 4.4),
                Map.of("name", "什刹海", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "鸟巢", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "水立方", "type", "scenic", "duration", 60, "rating", 4.4),
                Map.of("name", "北海公园", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "景山公园", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "雍和宫", "type", "temple", "duration", 90, "rating", 4.7),
                Map.of("name", "恭王府", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "798艺术区", "type", "museum", "duration", 120, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("杭州", List.of(
                Map.of("name", "西湖", "type", "scenic", "duration", 180, "rating", 4.9),
                Map.of("name", "灵隐寺", "type", "temple", "duration", 120, "rating", 4.8),
                Map.of("name", "雷峰塔", "type", "scenic", "duration", 90, "rating", 4.7),
                Map.of("name", "河坊街", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "龙井村", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "千岛湖", "type", "scenic", "duration", 300, "rating", 4.8),
                Map.of("name", "断桥", "type", "scenic", "duration", 30, "rating", 4.6),
                Map.of("name", "西溪湿地", "type", "scenic", "duration", 180, "rating", 4.7),
                Map.of("name", "宋城", "type", "scenic", "duration", 240, "rating", 4.6),
                Map.of("name", "九溪烟树", "type", "scenic", "duration", 90, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("上海", List.of(
                Map.of("name", "外滩", "type", "scenic", "duration", 90, "rating", 4.8),
                Map.of("name", "东方明珠", "type", "scenic", "duration", 120, "rating", 4.7),
                Map.of("name", "豫园", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "城隍庙", "type", "temple", "duration", 60, "rating", 4.5),
                Map.of("name", "南京路", "type", "shopping", "duration", 120, "rating", 4.6),
                Map.of("name", "田子坊", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "迪士尼", "type", "scenic", "duration", 480, "rating", 4.8),
                Map.of("name", "新天地", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "陆家嘴", "type", "scenic", "duration", 60, "rating", 4.6),
                Map.of("name", "中华艺术宫", "type", "museum", "duration", 120, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("成都", List.of(
                Map.of("name", "宽窄巷子", "type", "shopping", "duration", 90, "rating", 4.7),
                Map.of("name", "锦里", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "武侯祠", "type", "temple", "duration", 120, "rating", 4.7),
                Map.of("name", "大熊猫基地", "type", "scenic", "duration", 180, "rating", 4.9),
                Map.of("name", "杜甫草堂", "type", "temple", "duration", 90, "rating", 4.6),
                Map.of("name", "春熙路", "type", "shopping", "duration", 120, "rating", 4.5),
                Map.of("name", "青城山", "type", "scenic", "duration", 240, "rating", 4.8),
                Map.of("name", "都江堰", "type", "scenic", "duration", 180, "rating", 4.8),
                Map.of("name", "金沙遗址", "type", "museum", "duration", 120, "rating", 4.6),
                Map.of("name", "人民公园", "type", "park", "duration", 60, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("西安", List.of(
                Map.of("name", "兵马俑", "type", "museum", "duration", 180, "rating", 4.9),
                Map.of("name", "大雁塔", "type", "temple", "duration", 90, "rating", 4.7),
                Map.of("name", "华清宫", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "回民街", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "城墙", "type", "scenic", "duration", 120, "rating", 4.7),
                Map.of("name", "陕西历史博物馆", "type", "museum", "duration", 180, "rating", 4.8),
                Map.of("name", "钟楼", "type", "scenic", "duration", 60, "rating", 4.6),
                Map.of("name", "鼓楼", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "大唐不夜城", "type", "shopping", "duration", 120, "rating", 4.7),
                Map.of("name", "碑林博物馆", "type", "museum", "duration", 90, "rating", 4.6)
        ));
        CITY_ATTRACTIONS.put("苏州", List.of(
                Map.of("name", "拙政园", "type", "scenic", "duration", 120, "rating", 4.8),
                Map.of("name", "虎丘", "type", "scenic", "duration", 90, "rating", 4.7),
                Map.of("name", "留园", "type", "scenic", "duration", 90, "rating", 4.7),
                Map.of("name", "平江路", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "寒山寺", "type", "temple", "duration", 60, "rating", 4.5),
                Map.of("name", "山塘街", "type", "shopping", "duration", 60, "rating", 4.6),
                Map.of("name", "周庄", "type", "scenic", "duration", 180, "rating", 4.7),
                Map.of("name", "同里", "type", "scenic", "duration", 180, "rating", 4.6),
                Map.of("name", "苏州博物馆", "type", "museum", "duration", 120, "rating", 4.7),
                Map.of("name", "观前街", "type", "shopping", "duration", 90, "rating", 4.4)
        ));
        CITY_ATTRACTIONS.put("南京", List.of(
                Map.of("name", "中山陵", "type", "scenic", "duration", 120, "rating", 4.8),
                Map.of("name", "夫子庙", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "明孝陵", "type", "scenic", "duration", 120, "rating", 4.7),
                Map.of("name", "总统府", "type", "museum", "duration", 90, "rating", 4.7),
                Map.of("name", "玄武湖", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "秦淮河", "type", "scenic", "duration", 90, "rating", 4.5),
                Map.of("name", "侵华日军南京大屠杀遇难同胞纪念馆", "type", "museum", "duration", 90, "rating", 4.8),
                Map.of("name", "灵谷寺", "type", "temple", "duration", 60, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("重庆", List.of(
                Map.of("name", "洪崖洞", "type", "scenic", "duration", 60, "rating", 4.7),
                Map.of("name", "解放碑", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "磁器口", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "长江索道", "type", "scenic", "duration", 30, "rating", 4.6),
                Map.of("name", "武隆天坑", "type", "scenic", "duration", 300, "rating", 4.8),
                Map.of("name", "大足石刻", "type", "scenic", "duration", 240, "rating", 4.8),
                Map.of("name", "南山一棵树", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "朝天门", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "三峡博物馆", "type", "museum", "duration", 120, "rating", 4.6),
                Map.of("name", "观音桥步行街", "type", "shopping", "duration", 90, "rating", 4.4)
        ));
        CITY_ATTRACTIONS.put("长沙", List.of(
                Map.of("name", "岳麓山", "type", "scenic", "duration", 180, "rating", 4.7),
                Map.of("name", "橘子洲", "type", "scenic", "duration", 120, "rating", 4.7),
                Map.of("name", "太平街", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "湖南省博物馆", "type", "museum", "duration", 120, "rating", 4.8),
                Map.of("name", "天心阁", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "世界之窗", "type", "scenic", "duration", 240, "rating", 4.5),
                Map.of("name", "火宫殿", "type", "shopping", "duration", 60, "rating", 4.6)
        ));
        CITY_ATTRACTIONS.put("厦门", List.of(
                Map.of("name", "鼓浪屿", "type", "scenic", "duration", 240, "rating", 4.8),
                Map.of("name", "南普陀寺", "type", "temple", "duration", 90, "rating", 4.7),
                Map.of("name", "厦门大学", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "曾厝垵", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "环岛路", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "集美学村", "type", "scenic", "duration", 120, "rating", 4.5),
                Map.of("name", "中山路", "type", "shopping", "duration", 90, "rating", 4.5),
                Map.of("name", "厦门博物馆", "type", "museum", "duration", 120, "rating", 4.5),
                Map.of("name", "沙坡尾艺术西区", "type", "shopping", "duration", 90, "rating", 4.4)
        ));
        CITY_ATTRACTIONS.put("三亚", List.of(
                Map.of("name", "亚龙湾", "type", "scenic", "duration", 180, "rating", 4.8),
                Map.of("name", "天涯海角", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "南山寺", "type", "temple", "duration", 180, "rating", 4.7),
                Map.of("name", "蜈支洲岛", "type", "scenic", "duration", 300, "rating", 4.8),
                Map.of("name", "大小洞天", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "热带天堂森林公园", "type", "scenic", "duration", 120, "rating", 4.5),
                Map.of("name", "鹿回头", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "三亚千古情", "type", "museum", "duration", 120, "rating", 4.5),
                Map.of("name", "第一市场", "type", "shopping", "duration", 90, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("大理", List.of(
                Map.of("name", "洱海", "type", "scenic", "duration", 240, "rating", 4.8),
                Map.of("name", "大理古城", "type", "shopping", "duration", 120, "rating", 4.6),
                Map.of("name", "崇圣寺三塔", "type", "temple", "duration", 90, "rating", 4.7),
                Map.of("name", "苍山", "type", "scenic", "duration", 240, "rating", 4.7),
                Map.of("name", "双廊", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "喜洲古镇", "type", "scenic", "duration", 90, "rating", 4.5),
                Map.of("name", "蝴蝶泉", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "大理白族自治州博物馆", "type", "museum", "duration", 120, "rating", 4.5),
                Map.of("name", "洋人街", "type", "shopping", "duration", 60, "rating", 4.3)
        ));
        CITY_ATTRACTIONS.put("丽江", List.of(
                Map.of("name", "丽江古城", "type", "shopping", "duration", 180, "rating", 4.7),
                Map.of("name", "玉龙雪山", "type", "scenic", "duration", 300, "rating", 4.8),
                Map.of("name", "束河古镇", "type", "scenic", "duration", 120, "rating", 4.6),
                Map.of("name", "泸沽湖", "type", "scenic", "duration", 360, "rating", 4.8),
                Map.of("name", "蓝月谷", "type", "scenic", "duration", 90, "rating", 4.7),
                Map.of("name", "拉市海", "type", "scenic", "duration", 120, "rating", 4.5),
                Map.of("name", "木府", "type", "scenic", "duration", 60, "rating", 4.6),
                Map.of("name", "东巴文化博物馆", "type", "museum", "duration", 120, "rating", 4.5),
                Map.of("name", "四方街", "type", "shopping", "duration", 60, "rating", 4.5)
        ));
        CITY_ATTRACTIONS.put("广州", List.of(
                Map.of("name", "广州塔", "type", "scenic", "duration", 120, "rating", 4.7),
                Map.of("name", "陈家祠", "type", "museum", "duration", 90, "rating", 4.6),
                Map.of("name", "沙面", "type", "scenic", "duration", 90, "rating", 4.5),
                Map.of("name", "北京路", "type", "shopping", "duration", 120, "rating", 4.5),
                Map.of("name", "白云山", "type", "scenic", "duration", 180, "rating", 4.6),
                Map.of("name", "长隆欢乐世界", "type", "scenic", "duration", 300, "rating", 4.7),
                Map.of("name", "珠江夜游", "type", "scenic", "duration", 90, "rating", 4.6)
        ));
        CITY_ATTRACTIONS.put("武汉", List.of(
                Map.of("name", "黄鹤楼", "type", "scenic", "duration", 90, "rating", 4.7),
                Map.of("name", "东湖", "type", "scenic", "duration", 180, "rating", 4.6),
                Map.of("name", "户部巷", "type", "shopping", "duration", 60, "rating", 4.5),
                Map.of("name", "武汉大学", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "归元禅寺", "type", "temple", "duration", 60, "rating", 4.5),
                Map.of("name", "长江大桥", "type", "scenic", "duration", 60, "rating", 4.6),
                Map.of("name", "汉口江滩", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "湖北省博物馆", "type", "museum", "duration", 180, "rating", 4.8),
                Map.of("name", "江汉路步行街", "type", "shopping", "duration", 90, "rating", 4.4)
        ));
        CITY_ATTRACTIONS.put("哈尔滨", List.of(
                Map.of("name", "冰雪大世界", "type", "scenic", "duration", 180, "rating", 4.7),
                Map.of("name", "中央大街", "type", "shopping", "duration", 90, "rating", 4.6),
                Map.of("name", "圣索菲亚大教堂", "type", "scenic", "duration", 60, "rating", 4.7),
                Map.of("name", "太阳岛", "type", "scenic", "duration", 120, "rating", 4.5),
                Map.of("name", "东北虎林园", "type", "scenic", "duration", 90, "rating", 4.6),
                Map.of("name", "松花江", "type", "scenic", "duration", 60, "rating", 4.5),
                Map.of("name", "哈尔滨极地馆", "type", "museum", "duration", 120, "rating", 4.5),
                Map.of("name", "老道外中华巴洛克", "type", "scenic", "duration", 90, "rating", 4.5)
        ));
    }

    /**
     * 从 TripVersion JSON 中获取当前活动列表
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getActivitiesFromVersion(TripVersion version) {
        if (version == null || version.getActivities() == null || version.getActivities().isBlank()) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> activities = jsonUtils.fromJson(version.getActivities(), List.class);
        return activities != null ? new ArrayList<>(activities) : new ArrayList<>();
    }

    /**
     * 在 TripVersion JSON 活动列表中查找活动
     * 匹配策略: 1) id 精确匹配  2) seq + poiName 匹配  3) 纯 poiName 匹配
     */
    private Map<String, Object> findActivityInVersion(List<Map<String, Object>> activities, 
                                                       String activityId, String activityName, Integer seq) {
        if (activities == null) return null;
        log.info("查找活动: id={}, name={}, seq={}, json活动数={}", activityId, activityName, seq, activities.size());

        // 策略1: 按 id 精确匹配
        if (activityId != null && !activityId.isEmpty()) {
            for (Map<String, Object> act : activities) {
                String id = (String) act.get("id");
                if (activityId.equals(id)) {
                    return act;
                }
            }
        }

        // 策略2: 按 seq + 名称匹配（最可靠，兼容 poi_name/poiName/name）
        if (seq != null && activityName != null && !activityName.isEmpty()) {
            for (Map<String, Object> act : activities) {
                Object seqObj = act.get("seq");
                int actSeq = seqObj != null ? ((Number) seqObj).intValue() : -1;
                String poiName = nameOf(act);
                if (actSeq == seq && activityName.equals(poiName)) {
                    return act;
                }
            }
        }

        // 策略3: 按名称匹配
        if (activityName != null && !activityName.isEmpty()) {
            for (Map<String, Object> act : activities) {
                if (activityName.equals(nameOf(act))) {
                    return act;
                }
            }
        }

        // 策略4: 按 seq 匹配（兜底）
        if (seq != null) {
            for (Map<String, Object> act : activities) {
                Object seqObj = act.get("seq");
                int actSeq = seqObj != null ? ((Number) seqObj).intValue() : -1;
                if (actSeq == seq) {
                    log.info("仅按seq匹配成功: seq={}", seq);
                    return act;
                }
            }
        }

        return null;
    }

    /**
     * 根据名称在 TripVersion JSON 活动列表中查找活动
     */
    private Map<String, Object> findActivityByNameInVersion(List<Map<String, Object>> activities, String name) {
        if (name == null || name.isEmpty() || activities == null) {
            return null;
        }
        for (Map<String, Object> act : activities) {
            if (name.equals(nameOf(act))) {
                return act;
            }
        }
        return null;
    }

    /**
     * 将 TripVersion JSON 活动转为 Activity 实体（用于兼容 findAlternatives 等方法）
     */
    private Activity toActivityEntity(Map<String, Object> actMap) {
        Activity act = new Activity();
        if (actMap == null) {
            act.setPoiName("未知景点");
            act.setActivityType("scenic");
            return act;
        }
        act.setId((String) actMap.get("id"));
        act.setPoiName(nameOf(actMap));
        act.setActivityType(String.valueOf(actMap.getOrDefault("activity_type",
                actMap.getOrDefault("activityType", actMap.getOrDefault("type", "visit")))));
        act.setPoiAddress((String) actMap.get("poi_address"));
        act.setPoiCategory((String) actMap.getOrDefault("poi_category", actMap.get("poiCategory")));
        act.setPriority((String) actMap.get("priority"));
        act.setDurationMin(actMap.get("durationMin") != null ? ((Number) actMap.get("durationMin")).intValue() : null);
        act.setNotes((String) actMap.get("notes"));
        act.setSlogan((String) actMap.get("slogan"));
        return act;
    }

    /**
     * 新版本号 = max(当前版本, 库中最新版本) + 1
     *
     * <p>原来直接用 {@code currentVersion.getVersionNum() + 1}：一旦行程被回退到历史版本，
     * 或并发替换写入了更大的版本号，current_version_id 就不再是最大号，新版本会撞号
     * （ISSUE-007 附带修复）。</p>
     */
    int nextVersionNum(TripVersion currentVersion, TripVersion latestVersion) {
        int currentNum = currentVersion != null && currentVersion.getVersionNum() != null
                ? currentVersion.getVersionNum() : 0;
        int latestNum = latestVersion != null && latestVersion.getVersionNum() != null
                ? latestVersion.getVersionNum() : 0;
        return Math.max(currentNum, latestNum) + 1;
    }

    /**
     * 加载行程并做属主校验（ISSUE-007）
     *
     * <p>此前这两个接口只校验"行程是否存在"，任何拿到 tripId 的登录用户都能读取
     * 他人行程的活动明细，甚至改写活动、插入新版本并把 current_version_id 指过去。
     * 与 TripService#updateTrip / #deleteTrip 的口径保持一致。</p>
     *
     * @param requireOwnership true=写操作（必须本人，公开行程也不允许被他人改写）；
     *                         false=读操作（本人或已公开，与 TripService#getTripById 一致）
     */
    private Trip loadOwnedTrip(String tripId, String userId, boolean requireOwnership) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            log.warn("行程不存在: {}", tripId);
            throw BizException.notFound("行程", tripId);
        }
        // 与 TripVersionService 共用同一份可见性口径（ISSUE-009 收敛）
        if (requireOwnership) {
            AccessGuards.requireOwnership("行程", tripId, trip.getUserId(), userId);
        } else {
            AccessGuards.requireReadable("行程", tripId, trip.getUserId(),
                    Boolean.TRUE.equals(trip.getIsPublic()), userId);
        }
        return trip;
    }

    /**
     * 获取景点备选项
     *
     * @param userId 当前登录用户，用于属主校验（ISSUE-007）
     */
    public AlternativesResponse getAlternatives(GetAlternativesRequest request, String userId) {
        log.info("获取景点备选项: tripId={}, activityId={}, activityName={}", 
                request.getTripId(), request.getActivityId(), request.getActivityName());

        // 1. 验证行程存在 + 属主校验（读：本人或公开行程）
        Trip trip = loadOwnedTrip(request.getTripId(), userId, false);

        // 2. 获取当前版本和活动列表（从 TripVersion JSON）
        TripVersion currentVersion = trip.getCurrentVersionId() != null 
                ? versionRepository.findById(trip.getCurrentVersionId()) : null;
        List<Map<String, Object>> versionActivities = getActivitiesFromVersion(currentVersion);
        log.info("当前版本活动数: {}, versionId={}", versionActivities.size(), 
                currentVersion != null ? currentVersion.getId() : "null");

        // 3. 在 JSON 活动列表中查找原活动（按 ID，再按 seq+name，最后按名称）
        Map<String, Object> originalActMap = findActivityInVersion(versionActivities, 
                request.getActivityId(), request.getActivityName(), request.getSeq());
        if (originalActMap == null) {
            originalActMap = findActivityByNameInVersion(versionActivities, request.getActivityName());
        }
        
        // 4. 如果还是找不到，创建临时活动信息用于推荐
        Activity originalActivity;
        if (originalActMap != null) {
            originalActivity = toActivityEntity(originalActMap);
            log.info("找到原活动: id={}, name={}, type={}", 
                    originalActivity.getId(), originalActivity.getPoiName(), originalActivity.getActivityType());
        } else {
            log.warn("活动未在版本中找到，使用请求参数: activityId={}, activityName={}", 
                    request.getActivityId(), request.getActivityName());
            originalActivity = new Activity();
            originalActivity.setPoiName(request.getActivityName() != null ? request.getActivityName() : "未知景点");
            originalActivity.setActivityType(request.getActivityType() != null ? request.getActivityType() : "scenic");
        }

        // 5. 获取城市信息
        String city = request.getCity() != null && !request.getCity().isEmpty() 
                ? request.getCity() 
                : extractCityFromTrip(trip);
        log.info("使用城市: {}", city != null ? city : "未识别");

        // 6. 获取备选项
        int limit = request.getLimit() != null ? request.getLimit() : 5;
        double radiusKm = request.getRadiusKm() != null ? request.getRadiusKm() : 5.0;

        List<ActivityAlternative> alternatives = findAlternatives(
                originalActivity, city, limit, radiusKm, versionActivities);

        log.info("找到 {} 个备选项", alternatives.size());

        return AlternativesResponse.builder()
                .tripId(request.getTripId())
                .activityId(request.getActivityId())
                .originalName(originalActivity.getPoiName())
                .originalType(originalActivity.getActivityType())
                .alternatives(alternatives)
                .count(alternatives.size())
                .responseTime(LocalDateTime.now())
                .build();
    }

    /**
     * 替换景点
     *
     * @param userId 当前登录用户，用于属主校验（ISSUE-007）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> replaceActivity(ReplaceActivityRequest request, String userId) {
        log.info("替换景点: tripId={}, activityId={}, activityName={}, seq={}", 
                request.getTripId(), request.getActivityId(), request.getActivityName(), request.getSeq());

        // 1. 验证行程存在 + 属主校验（写：必须本人，公开行程也不允许改写）
        Trip trip = loadOwnedTrip(request.getTripId(), userId, true);

        // 2. 获取当前版本
        TripVersion currentVersion = versionRepository.findById(trip.getCurrentVersionId());
        if (currentVersion == null) {
            throw BizException.notFound("版本", trip.getCurrentVersionId());
        }

        // 3. 从 TripVersion JSON 获取活动列表（关键修复：不再依赖 activityRepository）
        List<Map<String, Object>> activities = getActivitiesFromVersion(currentVersion);
        log.info("当前版本活动数: {}", activities.size());

        // 4. 在 JSON 中查找要替换的活动（按 ID，再按 seq+name，最后按名称）
        Map<String, Object> oldActivity = findActivityInVersion(activities,
                request.getActivityId(), request.getActivityName(), request.getSeq());
        if (oldActivity == null) {
            log.warn("未在版本JSON中找到活动: activityId={}, name={}, seq={}",
                    request.getActivityId(), request.getActivityName(), request.getSeq());
            for (Map<String, Object> a : activities) {
                log.debug("  JSON活动: id={}, name={}, seq={}",
                        a.get("id"), nameOf(a), a.get("seq"));
            }
            throw BizException.notFound("活动", request.getActivityId() != null ? request.getActivityId() : request.getActivityName());
        }

        int activityIndex = -1;
        for (int i = 0; i < activities.size(); i++) {
            Map<String, Object> act = activities.get(i);
            String actId = (String) act.get("id");
            if (oldActivity.get("id") != null && oldActivity.get("id").equals(actId)) {
                activityIndex = i;
                break;
            }
        }
        if (activityIndex == -1) {
            Object oldSeq = oldActivity.get("seq");
            String oldName = nameOf(oldActivity);
            for (int i = 0; i < activities.size(); i++) {
                Map<String, Object> act = activities.get(i);
                Object actSeq = act.get("seq");
                String actName = nameOf(act);
                if (oldSeq != null && actSeq != null && ((Number) oldSeq).intValue() == ((Number) actSeq).intValue()) {
                    activityIndex = i;
                    break;
                }
                if (oldName != null && oldName.equals(actName)) {
                    activityIndex = i;
                    break;
                }
            }
        }
        if (activityIndex == -1) {
            throw BizException.notFound("活动", request.getActivityId() != null ? request.getActivityId() : request.getActivityName());
        }

        String oldName = nameOf(oldActivity);
        log.info("找到要替换的活动: index={}, name={}", activityIndex, oldName);

        String city = extractCityFromTrip(trip);

        // 5. 更新活动信息（同步 poi_name / poiName / name，前端与 routes 均依赖）
        Map<String, Object> newActivity = new HashMap<>(oldActivity);
        newActivity.put("name", request.getAlternativeName());
        newActivity.put("poiName", request.getAlternativeName());
        newActivity.put("poi_name", request.getAlternativeName());
        newActivity.put("replacedFrom", oldName);
        newActivity.put("replacedAt", LocalDateTime.now().toString());
        // 清除旧景点坐标与距离，替换后强制重新解析
        newActivity.remove("lat");
        newActivity.remove("lng");
        newActivity.remove("travel_distance_km");
        newActivity.remove("travelDistanceKm");
        newActivity.remove("travel_duration_min");
        newActivity.remove("travelDurationMin");
        // 搜索换入：携带目标 POI 坐标/地址时直接写入（resolveCoord 首级命中，无需地理编码）
        if (request.getLat() != null && request.getLng() != null) {
            newActivity.put("lat", request.getLat());
            newActivity.put("lng", request.getLng());
        }
        if (request.getAddress() != null && !request.getAddress().isBlank()) {
            newActivity.put("poi_address", request.getAddress());
            newActivity.put("poiAddress", request.getAddress());
        }
        String actType = String.valueOf(newActivity.getOrDefault("activityType",
                newActivity.getOrDefault("activity_type", "visit")));
        if (request.getNotes() != null) {
            newActivity.put("notes", request.getNotes());
        } else {
            String typePrefix = switch (actType) {
                case "meal" -> "用餐";
                case "transit" -> "交通";
                case "stay" -> "住宿";
                case "shopping" -> "购物";
                default -> "游览";
            };
            newActivity.put("notes", typePrefix + request.getAlternativeName());
        }
        newActivity.put("slogan", sloganService.generateSlogan(request.getAlternativeName(), actType, request.getTripId()));

        activities.set(activityIndex, newActivity);

        // 6. 替换后重算邻接段真实距离/时长（前驱→新、新→后继），并回写坐标
        recomputeAdjacentTravel(activities, activityIndex, city);

        // 6.5 真实路程时间反映到下一起点：start_i ≥ end_{i-1} + travel_{i-1}
        resequenceDayByTravel(activities, activityIndex);

        // 7. 按最新活动重建 routes（distance_km 与 activity.travel_distance_km 一致）
        List<Map<String, Object>> newRoutes = buildRoutesFromActivities(activities);

        // 8. 保存新版本
        TripVersion newVersion = new TripVersion();
        newVersion.setId(UUID.randomUUID().toString().replace("-", ""));
        newVersion.setTripId(request.getTripId());
        newVersion.setVersionNum(nextVersionNum(currentVersion,
                versionRepository.findLatestByTripId(request.getTripId())));
        newVersion.setParentVersionId(currentVersion.getId());
        newVersion.setActivities(jsonUtils.toJson(activities));
        newVersion.setRoutes(jsonUtils.toJson(newRoutes));
        newVersion.setConflicts("[]");
        newVersion.setStats(currentVersion.getStats());
        newVersion.setFeedback("替换景点: " + oldName + " -> " + request.getAlternativeName());
        newVersion.setSolverMeta("{}");
        newVersion.setStatus("completed");

        versionRepository.insert(newVersion);

        // 9. 更新行程当前版本
        trip.setCurrentVersionId(newVersion.getId());
        tripRepository.updateById(trip);

        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        result.put("tripId", request.getTripId());
        result.put("oldActivityName", oldName);
        result.put("newActivityName", request.getAlternativeName());
        result.put("newVersionId", newVersion.getId());
        result.put("versionNum", newVersion.getVersionNum());
        // 返回重算后的邻接段，便于前端立即刷新
        Map<String, Object> prevLeg = activityIndex > 0
                ? Map.of("from", nameOf(activities.get(activityIndex - 1)),
                         "to", request.getAlternativeName(),
                         "distanceKm", num(activities.get(activityIndex - 1).get("travel_distance_km")),
                         "durationMin", num(firstNonBlank(activities.get(activityIndex - 1).get("travelDurationMin"),
                                 activities.get(activityIndex - 1).get("travel_duration_min"))))
                : Map.of();
        Map<String, Object> nextLeg = activityIndex < activities.size() - 1
                ? Map.of("from", request.getAlternativeName(),
                         "to", nameOf(activities.get(activityIndex + 1)),
                         "distanceKm", num(newActivity.get("travel_distance_km")),
                         "durationMin", num(firstNonBlank(newActivity.get("travelDurationMin"),
                                 newActivity.get("travel_duration_min"))))
                : Map.of();
        result.put("previousLeg", prevLeg);
        result.put("nextLeg", nextLeg);

        log.info("替换景点成功: {} -> {}, version={}, prevLeg={}, nextLeg={}",
                oldName, request.getAlternativeName(), newVersion.getVersionNum(), prevLeg, nextLeg);

        return result;
    }

    // ==========================================================
    // 功能 2「规划后对话改稿」：四类动作的统一落地入口（v1.41.0）
    //
    // 之所以放在这里而不是另起一个 Service：版本落库、邻接路程重算、当天顺延、
    // routes 重建这套东西只在本类里有完整实现。另起一个服务必然要抄一遍 ——
    // 抄过去的那份迟早和这份漂移（"改完时间没重算距离"这类 bug 就是这么来的）。
    // 所以对外只暴露下面这一个入口，四类动作共用同一条"改完 → 重算 → 存新版本"的链路。
    // ==========================================================

    /**
     * 执行一次行程改写。
     *
     * @return {@code success / tripId / newVersionId / versionNum / summary}；
     *         无法落地（目标不存在、指令不完整）时 {@code success=false} 且带 {@code message}，
     *         <b>不抛异常</b> —— 用户说了一句我们理解不了的话是正常业务结果，不是服务端错误。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> applyEditIntent(String tripId, String userId, ItineraryEditCommand cmd) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tripId", tripId);
        if (cmd == null || cmd.getAction() == null || cmd.getAction().isBlank()) {
            result.put("success", false);
            result.put("message", "没能理解这句改稿指令");
            return result;
        }
        Trip trip = loadOwnedTrip(tripId, userId, true);
        TripVersion currentVersion = versionRepository.findById(trip.getCurrentVersionId());
        if (currentVersion == null) {
            result.put("success", false);
            result.put("message", "当前行程没有可修改的版本");
            return result;
        }
        List<Map<String, Object>> activities = getActivitiesFromVersion(currentVersion);
        if (activities.isEmpty() && !"undo".equals(cmd.getAction())) {
            result.put("success", false);
            result.put("message", "当前行程还没有安排任何活动");
            return result;
        }
        String city = extractCityFromTrip(trip);

        // ---- 硬闸门：泛指词绝不落地（v1.42.0 功能 2A） ----
        // 放在唯一入口而不是 add/replace 各自分支里：两个分支各判一次，必然漏一处
        // （ISSUE-052 的教训）。闸门之后，"咖啡馆"这种词不可能变成行程里的活动。
        Map<String, Object> gate = vagueNameGate(cmd, trip);
        if (gate != null) {
            return gate;
        }

        return switch (cmd.getAction()) {
            case "replace" -> replaceByCommand(tripId, userId, cmd);
            case "remove" -> removeByCommand(trip, currentVersion, activities, cmd, city);
            case "add" -> addByCommand(trip, currentVersion, activities, cmd, city);
            case "retime" -> retimeByCommand(trip, currentVersion, activities, cmd, city);
            case "diagnose" -> diagnoseByCommand(trip, activities, cmd);
            case "transport" -> transportByCommand(trip, currentVersion, activities, cmd, city);
            case "swap" -> swapByCommand(trip, currentVersion, activities, cmd, city);
            case "move" -> moveByCommand(trip, currentVersion, activities, cmd, city);
            case "shift" -> shiftByCommand(trip, currentVersion, activities, cmd, city);
            case "undo" -> undoByCommand(trip, currentVersion, cmd);
            default -> {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("tripId", tripId);
                r.put("success", false);
                r.put("message", "不支持的改写动作: " + cmd.getAction());
                yield r;
            }
        };
    }

    /**
     * 硬闸门：newName 是"一类需求"而不是地名时，一律不落地（v1.42.0 功能 2A）。
     *
     * <p>用户说「加个咖啡馆」「换成别的博物馆」时给的是需求。v1.41.x 把它当人名直接
     * 写进版本，行程里就多出一个没有坐标、没有营业时间的假活动，<b>而且全程不报错</b>。
     *
     * <p>这里不是"劝退"而是"转交"：返回 {@code needChoice=true}，让上层去拿候选
     * 给用户挑，挑完拿着真实地名再来落地。真地名（故宫、中山公园）一律放行。
     *
     * @return 需要用户先挑地点时的拒绝结果；放行则返回 {@code null}
     */
    private Map<String, Object> vagueNameGate(ItineraryEditCommand cmd, Trip trip) {
        if (cmd.getNewName() == null || cmd.getNewName().isBlank()) {
            return null; // 名字缺失是各分支自己的校验职责，不归闸门管
        }
        if (!PlacePhraseRules.isVague(cmd.getNewName())) {
            return null;
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", trip.getId());
        r.put("success", false);
        r.put("needChoice", true);
        r.put("message", "「" + cmd.getNewName() + "」是一类需求而不是具体地点，先挑一个再落地");
        return r;
    }

    /** replace 复用已经过实战检验的替换链路，不另写一份 */
    private Map<String, Object> replaceByCommand(String tripId, String userId, ItineraryEditCommand cmd) {
        if (isBlank(cmd.getTargetName()) || isBlank(cmd.getNewName())) {
            return fail(tripId, "替换需要说清把什么换成什么，例如「把故宫换成颐和园」");
        }
        ReplaceActivityRequest req = new ReplaceActivityRequest();
        req.setTripId(tripId);
        req.setActivityName(cmd.getTargetName());
        req.setAlternativeName(cmd.getNewName());
        req.setSeq(cmd.getDay()); // seq 仅用于辅助定位，day 在这里语义相近
        req.setLat(cmd.getLat());
        req.setLng(cmd.getLng());
        try {
            Map<String, Object> applied = replaceActivity(req, userId);
            applied.put("summary", "把 " + cmd.getTargetName() + " 换成了 " + cmd.getNewName());
            return applied;
        } catch (BizException e) {
            return fail(tripId, "没找到要替换的景点「" + cmd.getTargetName() + "」");
        }
    }

    private Map<String, Object> removeByCommand(Trip trip, TripVersion currentVersion,
                                                List<Map<String, Object>> activities,
                                                ItineraryEditCommand cmd, String city) {
        if (isBlank(cmd.getTargetName())) {
            return fail(trip.getId(), "删除需要说清去掉哪个景点，例如「去掉恭王府」");
        }
        int index = indexOfActivity(activities, cmd.getTargetName(), cmd.getDay());
        if (index < 0) {
            return fail(trip.getId(), "行程里没有找到「" + cmd.getTargetName() + "」");
        }
        Map<String, Object> removed = activities.remove(index);
        // 删除后原来的"前驱→后继"变成了新的邻接段，必须按真实路网重算，
        // 否则前端会继续显示被删掉那一跳的距离与耗时
        int reseqIndex = Math.min(index, activities.size() - 1);
        if (reseqIndex >= 0) {
            recomputeAdjacentTravel(activities, reseqIndex, city);
            resequenceDayByTravel(activities, reseqIndex);
        }
        return commitVersion(trip, currentVersion, activities,
                "删除景点: " + nameOf(removed), "去掉了 " + nameOf(removed));
    }

    /**
     * 新增活动：先判断当天放不放得下（v1.48.0）。
     *
     * <p>以前一律接在当天最后一项之后 —— 那天上午空着也接末尾、接完排到 22:30 也照接，
     * 用户看到的就是"改出来的行程不合理"。现在由 {@link DayFitRules} 算出落点：
     * <ul>
     *   <li>有空档 → 放进空档（新增活动的开始时间就是空档开头）</li>
     *   <li>只剩末尾接得上 → 接末尾（与旧行为一致）</li>
     *   <li>一个位置都没有 → <b>不落地</b>，返回 {@code needFitDecision} +
     *       {@code dayFit}（可替换候选 / 放入后会排到的时间），由编排层抛给用户选</li>
     * </ul>
     * 用户明确选了「仍要放入」（{@code cmd.force=true}）才跳过拦截放末尾 ——
     * 这是用户自己拍的板，编排层会如实告知顺延到几点。
     */
    private Map<String, Object> addByCommand(Trip trip, TripVersion currentVersion,
                                             List<Map<String, Object>> activities,
                                             ItineraryEditCommand cmd, String city) {
        if (isBlank(cmd.getNewName())) {
            return fail(trip.getId(), "新增需要说清加什么，例如「加个咖啡馆」");
        }
        int day = cmd.getDay() != null ? cmd.getDay() : lastDayOf(activities);
        int duration = cmd.getDurationMin() != null && cmd.getDurationMin() > 0
                ? cmd.getDurationMin() : DayFitRules.DEFAULT_DURATION_MIN;
        boolean force = Boolean.TRUE.equals(cmd.getForce());

        // 落点判定：用户已拍板「仍要放入」就不判了，直接按旧口径接末尾
        List<Map<String, Object>> dayActs = DayLoadRules.ofDay(activities, day);
        Map<String, Object> fit = DayFitRules.evaluate(dayActs, duration);
        if (!force && !Boolean.TRUE.equals(fit.get("fits"))) {
            return fitDecision(trip, cmd, day, duration, fit);
        }
        int position = force ? dayActs.size() : ((Number) fit.get("position")).intValue();
        String start = force ? nextStartAfter(activities, day) : String.valueOf(fit.get("start"));
        int insertAt = dayInsertIndex(activities, day, position);

        Map<String, Object> created = new LinkedHashMap<>();
        created.put("id", "act-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        created.put("seq", 0); // 落位后统一按列表顺序重排
        created.put("name", cmd.getNewName());
        created.put("poi_name", cmd.getNewName());
        created.put("poiName", cmd.getNewName());
        created.put("activity_type", "visit");
        created.put("activityType", "visit");
        created.put("priority", "must"); // 用户点名要加的，等同必去
        created.put("duration_min", duration);
        created.put("durationMin", duration);
        created.put("day", day);
        created.put("status", "scheduled");
        created.put("notes", "游览" + cmd.getNewName());
        created.put("slogan", sloganService.generateSlogan(cmd.getNewName(), "visit", trip.getId()));
        if (cmd.getLat() != null && cmd.getLng() != null) {
            created.put("lat", cmd.getLat());
            created.put("lng", cmd.getLng());
        }
        // 新活动两套字段都写：planner 的真实版本用 camelCase，旧代码/诊断按 snake_case 读，
        // 只写一套会让新活动在另一半链路里"没有时间"（v1.50.0 冒烟实测）
        created.put("scheduled_start", start);
        created.put("scheduledStart", start);

        activities.add(insertAt, created);
        // 邻接段重算后 resequence 会把实际路程补上：空档放不下真实路程时只顺延新活动本身，
        // 空档放得下时后续安排原样不动 —— 这两种结果都是对的
        recomputeAdjacentTravel(activities, insertAt, city);
        resequenceDayByTravel(activities, insertAt);
        // 前端按 seq 排序渲染（与拖拽落库同一口径）：插进当天中间后必须重排，
        // 否则新活动会带着"全表最大 seq"掉到当天末尾，时间顺序与展示顺序对不上
        resequenceSeq(activities);

        // 新活动必须带完整的时间区间（start + end）：前端只有拿到 end 才会显示
        // 「几点到几点」。resequence 只给被顺延的活动补 end，起点没被顺延的新活动
        // 如果不补，卡片上就永远缺这一段（v1.50.0 用户实测）。
        Object finalStart = firstNonBlank(created.get("scheduledStart"), firstNonBlank(created.get("scheduled_start"), created.get("startTime")));
        String placedStart = finalStart == null ? start : String.valueOf(finalStart);
        LocalTime placedStartAt = parseClock(placedStart);
        if (placedStartAt != null) {
            String placedEnd = clock(placedStartAt.plusMinutes(duration));
            created.put("scheduled_end", placedEnd);
            created.put("scheduledEnd", placedEnd);
            if (created.containsKey("endTime")) {
                created.put("endTime", placedEnd);
            }
        }

        Map<String, Object> result = commitVersion(trip, currentVersion, activities,
                "新增景点: " + cmd.getNewName(),
                // 摘要带上落点：用户能直接看见"放在了哪天几点"，而不是只看见"新增了 X"
                "新增了 " + cmd.getNewName() + "，放在第 " + day + " 天 " + placedStart);
        result.put("day", day);
        result.put("placedStart", placedStart);
        result.put("dayEnd", dayEndClock(activities, day));
        return result;
    }

    /**
     * 交换两个景点的先后位置（v1.50.0）。
     *
     * <p>用户实测：「请你帮我交换颐和园和国家博物馆的位置」以前没有对应动作，
     * 被误判成 replace，一个真景点被静默换成另一个景点的重复副本。交换是独立动作：
     * 只调先后顺序，行程里有什么景点一个不多、一个不少。
     *
     * <p>做法：交换列表引用（跨天时连 day 一起换）→ 重算 a、b 两处的邻接段 →
     * 受影响的天按"原来的最早开始时间"重排时间（时间跟着位置走，不出现"第二项比
     * 第一项早开始"的穿越）→ 全局重排 seq。
     *
     * <p>同一天与跨天都支持：同一天换的是先后，跨天换的是"在第几天"。
     */
    private Map<String, Object> swapByCommand(Trip trip, TripVersion currentVersion,
                                              List<Map<String, Object>> activities,
                                              ItineraryEditCommand cmd, String city) {
        if (isBlank(cmd.getTargetName()) || isBlank(cmd.getNewName())) {
            return fail(trip.getId(), "交换需要说清把哪两个景点换位置，例如「交换颐和园和国家博物馆的位置」");
        }
        int a = indexOfActivity(activities, cmd.getTargetName(), cmd.getDay());
        if (a < 0) {
            return fail(trip.getId(), "行程里没有找到「" + cmd.getTargetName() + "」");
        }
        // 第二个名字不按 day 过滤：两个景点常常不在同一天（说第几天时通常只指第一个），
        // 带上 day 会让跨天交换的第二名被过滤掉，用户明明说了完整指令却被告知"没找到"
        int b = indexOfActivity(activities, cmd.getNewName(), null);
        if (b < 0) {
            return fail(trip.getId(), "行程里没有找到「" + cmd.getNewName() + "」");
        }
        if (a == b) {
            return fail(trip.getId(), "「" + cmd.getTargetName() + "」和「"
                    + cmd.getNewName() + "」是同一个景点，不用交换");
        }

        Map<String, Object> actA = activities.get(a);
        Map<String, Object> actB = activities.get(b);
        int dayA = numToInt(actA.get("day"), 1);
        int dayB = numToInt(actB.get("day"), 1);
        // 名字要在交换引用之前记下来：交换后 nameOf(a) 读到的已经是另一个活动了
        String nameA = nameOf(actA);
        String nameB = nameOf(actB);
        // 时间锚点也要在交换前取：重排后当天的时间从"原最早开始时间"连续排下去
        String anchorA = earliestClockOfDay(activities, dayA);
        String anchorB = dayB == dayA ? anchorA : earliestClockOfDay(activities, dayB);
        java.time.LocalDate dateA = dateOfDay(activities, dayA);
        java.time.LocalDate dateB = dayB == dayA ? dateA : dateOfDay(activities, dayB);

        activities.set(a, actB);
        activities.set(b, actA);
        // 跨天交换时 day 跟着活动走，否则重排时间会按旧天次张冠李戴
        actA.put("day", dayB);
        actB.put("day", dayA);

        // 交换后 a、b 两处（及其后继）的邻接段全变了，逐处按真实路网重算
        recomputeAdjacentTravel(activities, Math.min(a, b), city);
        recomputeAdjacentTravel(activities, Math.max(a, b), city);

        // 时间跟着位置走：同一天交换后按新顺序重排；跨天则两天都要重排
        reflowDayTimes(activities, dayA, anchorA, dateA);
        if (dayB != dayA) {
            reflowDayTimes(activities, dayB, anchorB, dateB);
        }
        resequenceSeq(activities);

        return commitVersion(trip, currentVersion, activities,
                "交换位置: " + nameA + " <-> " + nameB,
                "把 " + nameA + " 和 " + nameB + " 的位置交换了");
    }

    /**
     * 把景点挪到另一天 / 另一个时段（v1.51.0）。
     *
     * <p>和 swap 的区别：swap 是"两个景点互换位置"，move 是"只动一个景点"。
     * 用户实测常见说法「把颐和园挪到第三天」「把故宫改到第二天上午」，
     * 以前都因为只认 retime 而失败（retime 要求给游览时长）。
     *
     * <p>落地口径：从原位置移除 → 换 day → 按目的地时段插入 → 重算新旧两处
     * 邻接段 → 两天各自按原最早开始时间重排（ISO 日期跟着天走）→ 全局重排 seq。
     * 同一天内的「挪到下午」只重排当天。
     */
    private Map<String, Object> moveByCommand(Trip trip, TripVersion currentVersion,
                                              List<Map<String, Object>> activities,
                                              ItineraryEditCommand cmd, String city) {
        if (isBlank(cmd.getTargetName())) {
            return fail(trip.getId(), "移动需要说清挪哪个景点，例如「把颐和园挪到第三天」");
        }
        int index = indexOfActivity(activities, cmd.getTargetName(), cmd.getSourceDay());
        if (index < 0) {
            return fail(trip.getId(), "行程里没有找到「" + cmd.getTargetName() + "」");
        }
        Map<String, Object> target = activities.get(index);
        String name = nameOf(target);
        int srcDay = numToInt(target.get("day"), 1);
        if (cmd.getDay() == null && isBlank(cmd.getTimeOfDay())) {
            return fail(trip.getId(), "要移动到哪里？可以说「挪到第三天」或「挪到下午」");
        }
        int destDay = cmd.getDay() != null ? cmd.getDay() : srcDay;
        if (destDay < 1) {
            return fail(trip.getId(), "目的地天次要大于 0");
        }
        int maxDay = Math.max(lastDayOf(activities), tripDayCount(trip));
        if (destDay > maxDay + 1) {
            return fail(trip.getId(), "行程目前只有 " + maxDay + " 天，不能移到第 " + destDay + " 天");
        }
        if (destDay == srcDay && isBlank(cmd.getTimeOfDay())) {
            return fail(trip.getId(), "「" + name + "」已经在第 " + srcDay
                    + " 天；要换到别的天请说「挪到第 N 天」");
        }

        String srcAnchor = earliestClockOfDay(activities, srcDay);
        java.time.LocalDate srcDate = dateForDay(activities, srcDay);
        String destAnchor = destDay == srcDay ? srcAnchor : earliestClockOfDay(activities, destDay);
        java.time.LocalDate destDate = destDay == srcDay ? srcDate : dateForDay(activities, destDay);
        if (srcAnchor == null) {
            srcAnchor = "09:00";
        }
        if (destAnchor == null) {
            // 目的地这天还没有活动：按用户说的时段落一个合理起点，
            // 否则「挪到第三天下午」会从 09:00 开始，和原话不符
            destAnchor = switch (isBlank(cmd.getTimeOfDay()) ? "" : cmd.getTimeOfDay()) {
                case "morning" -> "08:00";
                case "afternoon" -> "13:00";
                case "evening" -> "18:00";
                default -> "09:00";
            };
        }

        activities.remove(index);
        target.put("day", destDay);
        int insertAt = moveInsertIndex(activities, destDay, cmd.getTimeOfDay());
        activities.add(insertAt, target);

        // 旧位置的空缺与目的位置的邻接段都变了，两处都要按真实路网重算
        recomputeAdjacentTravel(activities, insertAt, city);
        if (index < activities.size() && index != insertAt) {
            recomputeAdjacentTravel(activities, index, city);
        }

        if (destDay == srcDay) {
            reflowDayTimes(activities, destDay, destAnchor, destDate);
        } else {
            if (hasDay(activities, srcDay)) {
                reflowDayTimes(activities, srcDay, srcAnchor, srcDate);
            }
            reflowDayTimes(activities, destDay, destAnchor, destDate);
        }
        resequenceSeq(activities);

        String summary = destDay == srcDay
                ? "把 " + name + " 挪到了" + (isBlank(cmd.getTimeOfDay())
                        ? "当天末尾" : timeOfDayLabel(cmd.getTimeOfDay()))
                : "把 " + name + " 从第 " + srcDay + " 天移到了第 " + destDay + " 天"
                        + timeOfDayLabel(cmd.getTimeOfDay());
        return commitVersion(trip, currentVersion, activities,
                "移动景点: " + name + " 第" + srcDay + "天 -> 第" + destDay + "天", summary);
    }

    /** 目的地插入位置：按时段插到该天第一项「不早于该时段起点」之前；没说时段则接在当天末尾 */
    private static int moveInsertIndex(List<Map<String, Object>> activities, int day, String timeOfDay) {
        int first = -1;
        int last = -1;
        for (int i = 0; i < activities.size(); i++) {
            if (numToInt(activities.get(i).get("day"), 1) != day) {
                continue;
            }
            if (first < 0) {
                first = i;
            }
            last = i;
        }
        if (first < 0) {
            // 目的地这天还没有活动：按天次插到相邻天的位置，保持全表按天有序
            for (int i = 0; i < activities.size(); i++) {
                if (numToInt(activities.get(i).get("day"), 1) > day) {
                    return i;
                }
            }
            return activities.size();
        }
        if (isBlank(timeOfDay)) {
            return last + 1;
        }
        int boundary = switch (timeOfDay) {
            case "morning" -> 6 * 60;
            case "afternoon" -> 12 * 60;
            case "evening" -> 17 * 60;
            default -> 0;
        };
        if (boundary > 0) {
            for (int i = first; i <= last; i++) {
                LocalTime start = readStart(activities.get(i));
                if (start != null && start.getHour() * 60 + start.getMinute() >= boundary) {
                    return i;
                }
            }
        }
        return last + 1;
    }

    private static boolean hasDay(List<Map<String, Object>> activities, int day) {
        for (Map<String, Object> a : activities) {
            if (numToInt(a.get("day"), 1) == day) {
                return true;
            }
        }
        return false;
    }

    /**
     * 行程总天数：优先按起止日期算，避免"行程 5 天、后 3 天还没排活动"时
     * 把「挪到第 4 天」误判成越界。
     */
    private static int tripDayCount(Trip trip) {
        if (trip == null || trip.getTimeStart() == null || trip.getTimeEnd() == null) {
            return 0;
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(
                trip.getTimeStart().toLocalDate(), trip.getTimeEnd().toLocalDate()) + 1;
        return days > 0 && days < 366 ? (int) days : 0;
    }

    /**
     * 某天的日期：优先用当天活动里的 ISO 日期；没有则按相邻天的日期推算。
     *
     * <p>移到全新一天时，活动本身还带着旧天的 ISO 日期，不重新算就会
     * 出现「第 3 天的故宫写着 11 月 1 日」。
     */
    private static java.time.LocalDate dateForDay(List<Map<String, Object>> activities, int day) {
        java.time.LocalDate direct = dateOfDay(activities, day);
        if (direct != null) {
            return direct;
        }
        for (int i = day - 1; i >= 1; i--) {
            java.time.LocalDate prev = dateOfDay(activities, i);
            if (prev != null) {
                return prev.plusDays(day - i);
            }
        }
        for (int i = day + 1; i <= lastDayOf(activities); i++) {
            java.time.LocalDate next = dateOfDay(activities, i);
            if (next != null) {
                return next.minusDays(i - day);
            }
        }
        return null;
    }

    private static String timeOfDayLabel(String timeOfDay) {
        if (isBlank(timeOfDay)) {
            return "";
        }
        return switch (timeOfDay) {
            case "morning" -> "上午";
            case "afternoon" -> "下午";
            case "evening" -> "晚上";
            default -> "";
        };
    }

    /**
     * 整体提前/推迟一段固定时间（v1.51.0）。
     *
     * <p>与 retime 的区别：retime 改的是游览时长；shift 改的是开始时刻。
     * 「故宫提前半小时」以前会被当成「故宫只留半小时」，把 3 小时压成 30 分钟。
     *
     * <p>支持三种范围：点名景点、指定某一天、指定某天的某个时段。
     * 单点提前时若撞上前一项，按「前项结束 + 路程」兜底，避免时间重叠。
     */
    private Map<String, Object> shiftByCommand(Trip trip, TripVersion currentVersion,
                                               List<Map<String, Object>> activities,
                                               ItineraryEditCommand cmd, String city) {
        Integer delta = cmd.getShiftMin();
        if (delta == null || delta == 0) {
            return fail(trip.getId(), "要说清提前或推迟多久，例如「故宫提前半小时」");
        }
        List<Map<String, Object>> targets = new ArrayList<>();
        int anchorIndex = -1;
        String targetName = null;
        if (!isBlank(cmd.getTargetName())) {
            int idx = indexOfActivity(activities, cmd.getTargetName(), cmd.getDay());
            if (idx < 0) {
                return fail(trip.getId(), "行程里没有找到「" + cmd.getTargetName() + "」");
            }
            anchorIndex = idx;
            targetName = nameOf(activities.get(idx));
            targets.add(activities.get(idx));
        } else if (cmd.getDay() != null) {
            for (Map<String, Object> a : activities) {
                if (numToInt(a.get("day"), 1) == cmd.getDay()) {
                    targets.add(a);
                }
            }
            if (targets.isEmpty()) {
                return fail(trip.getId(), "第 " + cmd.getDay() + " 天还没有安排任何活动");
            }
            if (!isBlank(cmd.getTimeOfDay())) {
                List<Map<String, Object>> part = DayLoadRules.ofTimeOfDay(targets, cmd.getTimeOfDay());
                if (part.isEmpty()) {
                    return fail(trip.getId(), "第 " + cmd.getDay() + " 天的"
                            + timeOfDayLabel(cmd.getTimeOfDay()) + "没有安排活动");
                }
                targets = part;
            }
        } else {
            return fail(trip.getId(), "要改哪个景点或哪天的安排？例如「故宫提前半小时」");
        }

        boolean single = targets.size() == 1 && anchorIndex >= 0;
        for (Map<String, Object> a : targets) {
            LocalTime start = readStart(a);
            if (start == null) {
                continue;
            }
            int dur = numToInt(firstNonBlank(a.get("durationMin"), a.get("duration_min")), 60);
            if (dur <= 0) {
                dur = 60;
            }
            LocalTime shifted = start.plusMinutes(delta);
            if (single && delta < 0) {
                // 提前撞上前一项时会重叠：压到「前项结束 + 路程」为止
                int prev = previousIndexInDay(activities, anchorIndex);
                if (prev >= 0) {
                    LocalTime prevEnd = readEnd(activities.get(prev));
                    if (prevEnd != null) {
                        int prevTravel = numToInt(firstNonBlank(
                                activities.get(prev).get("travelDurationMin"),
                                firstNonBlank(activities.get(prev).get("travel_duration_min"),
                                        activities.get(prev).get("travelTimeMin"))), 0);
                        LocalTime earliest = prevEnd.plusMinutes(Math.max(0, prevTravel));
                        if (shifted.isBefore(earliest)) {
                            shifted = earliest;
                        }
                    }
                }
            }
            putStart(a, shifted);
            putEnd(a, shifted.plusMinutes(dur));
        }
        if (single) {
            // 推迟会把后续活动挤到一起：按路程顺延，不让它们重叠
            resequenceDayByTravel(activities, anchorIndex);
        }
        resequenceSeq(activities);

        String amount = durationWords(Math.abs(delta));
        String direction = delta < 0 ? "提前了 " : "推迟了 ";
        String summary = targetName != null
                ? "把 " + targetName + " " + direction + amount
                : "把第 " + cmd.getDay() + " 天的安排" + direction + amount
                        + (isBlank(cmd.getTimeOfDay()) ? "" : "（" + timeOfDayLabel(cmd.getTimeOfDay()) + "）");
        return commitVersion(trip, currentVersion, activities,
                "时间平移: " + (targetName == null ? "第" + cmd.getDay() + "天" : targetName)
                        + " " + delta + "min", summary);
    }

    /** 同一列表里 index 之前、同一天最近的一项 */
    private static int previousIndexInDay(List<Map<String, Object>> activities, int index) {
        int day = numToInt(activities.get(index).get("day"), 1);
        for (int i = index - 1; i >= 0; i--) {
            if (numToInt(activities.get(i).get("day"), 1) == day) {
                return i;
            }
        }
        return -1;
    }

    private static String durationWords(int minutes) {
        int m = Math.max(1, minutes);
        if (m % 60 == 0) {
            return (m / 60) + " 小时";
        }
        if (m > 60) {
            return (m / 60) + " 小时 " + (m % 60) + " 分钟";
        }
        return m + " 分钟";
    }

    /**
     * 撤销上一步 / 回到指定历史版本（v1.51.0）。
     *
     * <p>用户说「撤销上一步」「恢复到 v3」时，期待的是"回到当时的安排"，
     * 而不是自己再描述一遍改什么。历史版本本来就完整保存着 activities，
     * 直接取目标版本的活动重建一版即可 —— 历史不删、版本号继续增长，
     * 用户还能再撤销回来。
     */
    private Map<String, Object> undoByCommand(Trip trip, TripVersion currentVersion,
                                              ItineraryEditCommand cmd) {
        List<TripVersion> versions = versionRepository.findByTripId(trip.getId(), 0, 100);
        if (versions == null || versions.isEmpty()) {
            return fail(trip.getId(), "当前行程还没有可回退的历史版本");
        }
        List<TripVersion> sorted = new ArrayList<>(versions);
        sorted.sort(Comparator.comparingInt(v -> v.getVersionNum() == null ? 0 : v.getVersionNum()));
        int currentNum = currentVersion.getVersionNum() == null ? 0 : currentVersion.getVersionNum();

        TripVersion target = null;
        if (cmd.getVersionNum() != null) {
            for (TripVersion v : sorted) {
                if (v.getVersionNum() != null && v.getVersionNum().equals(cmd.getVersionNum())) {
                    target = v;
                    break;
                }
            }
            if (target == null) {
                return fail(trip.getId(), "没找到版本 v" + cmd.getVersionNum());
            }
            if (target.getId() != null && target.getId().equals(currentVersion.getId())) {
                return fail(trip.getId(), "当前已经是 v" + cmd.getVersionNum() + " 了");
            }
        } else {
            for (TripVersion v : sorted) {
                if (v.getVersionNum() != null && v.getVersionNum() < currentNum) {
                    target = v; // 列表升序，循环结束时停在"当前版本之前最近的"一版
                }
            }
            if (target == null) {
                return fail(trip.getId(), "已经是最早的版本了，没有可撤销的改动");
            }
        }

        List<Map<String, Object>> restored = getActivitiesFromVersion(target);
        if (restored.isEmpty()) {
            return fail(trip.getId(), "v" + target.getVersionNum() + " 没有可恢复的活动");
        }
        return commitVersion(trip, currentVersion, restored,
                "撤销到 v" + target.getVersionNum(),
                "已撤销上一步，回到 v" + target.getVersionNum() + " 的安排");
    }

    /** 某天原本最早的开始时刻（HH:mm）；读不出时间返回 null */
    private static String earliestClockOfDay(List<Map<String, Object>> activities, int day) {
        LocalTime best = null;
        for (Map<String, Object> a : activities) {
            if (numToInt(a.get("day"), 1) != day) {
                continue;
            }
            LocalTime t = readStart(a);
            if (t != null && (best == null || t.isBefore(best))) {
                best = t;
            }
        }
        return best == null ? null : clock(best);
    }

    /**
     * 某天 ISO 时间里的日期（如 {@code 2026-11-01}）；该天没有 ISO 时间时返回 null。
     *
     * <p>真实版本数据是 {@code scheduledStart: 2026-11-01T09:00:00}，跨天交换后如果
     * 只改时分不改日期，故宫就会带着第 2 天的日期出现在第 1 天。
     */
    private static java.time.LocalDate dateOfDay(List<Map<String, Object>> activities, int day) {
        for (Map<String, Object> a : activities) {
            if (numToInt(a.get("day"), 1) != day) {
                continue;
            }
            for (String key : List.of("scheduledStart", "scheduled_start", "startTime")) {
                String s = String.valueOf(a.getOrDefault(key, ""));
                int tIdx = s.indexOf('T');
                if (tIdx > 0) {
                    try {
                        return java.time.LocalDate.parse(s.substring(0, tIdx));
                    } catch (Exception ignored) {
                        // 继续找下一个字段/活动
                    }
                }
            }
        }
        return null;
    }

    /**
     * 按列表顺序重排某天的时间：首项从 {@code anchor} 开始，之后 = 前一项结束 + 该段路程。
     *
     * <p>交换位置后时间必须跟着位置走，否则会出现「第二项比第一项早开始」这种穿越。
     * 重排只写 start/end，不碰 duration（时长是活动自己的属性，不随位置变）。
     */
    private static void reflowDayTimes(List<Map<String, Object>> activities, int day, String anchor,
                                        java.time.LocalDate dayDate) {
        LocalTime cursor = null;
        LocalTime anchored = parseClock(anchor);
        for (Map<String, Object> a : activities) {
            if (numToInt(a.get("day"), 1) != day) {
                continue;
            }
            int dur = numToInt(firstNonBlank(a.get("durationMin"), a.get("duration_min")), 60);
            if (dur <= 0) {
                dur = 60;
            }
            LocalTime start;
            if (cursor == null) {
                start = anchored != null ? anchored
                        : readStart(a);
                if (start == null) {
                    start = LocalTime.of(9, 0);
                }
            } else {
                start = cursor;
            }
            LocalTime end = start.plusMinutes(dur);
            putStart(a, start, dayDate);
            putEnd(a, end, dayDate);
            // travel_duration_min 挂在"从本项出发"的段上（本项 → 下一项），不是前一项
            int toNext = numToInt(firstNonBlank(a.get("travelDurationMin"), firstNonBlank(a.get("travel_duration_min"), a.get("travelTimeMin"))), 0);
            cursor = end.plusMinutes(Math.max(0, toNext));
        }
    }

    /**
     * 放不下时的询问结果：<b>不落版本、不改任何活动</b>（v1.48.0）。
     *
     * <p>{@code dayFit} 里必须带齐重新落地需要的全部信息：新地点名、时长、天次、坐标
     * （点选路径的意图里没有坐标），以及给前端渲染卡片用的候选与按钮文案。
     * 用户点选后由编排层据此合成指令再走一次落地。
     */
    private static Map<String, Object> fitDecision(Trip trip, ItineraryEditCommand cmd, int day,
                                                   int duration, Map<String, Object> fit) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", trip.getId());
        r.put("success", false);
        r.put("needFitDecision", true);
        Map<String, Object> dayFit = new LinkedHashMap<>();
        dayFit.put("day", day);
        dayFit.put("newName", cmd.getNewName());
        dayFit.put("durationMin", duration);
        if (cmd.getLat() != null && cmd.getLng() != null) {
            dayFit.put("lat", cmd.getLat());
            dayFit.put("lng", cmd.getLng());
        }
        dayFit.put("dayEnd", fit.get("dayEnd"));
        dayFit.put("projectedEnd", fit.get("projectedEnd"));
        dayFit.put("overrun", fit.get("overrun"));
        dayFit.put("replaceCandidates", fit.get("replaceCandidates"));
        dayFit.put("insertLabel", DayFitRules.insertLabel(day, fit));
        r.put("dayFit", dayFit);
        r.put("message", DayFitRules.askText(day, cmd.getNewName(), duration, fit));
        return r;
    }

    /**
     * 调时长。
     *
     * <p>刻意<b>不接受"太赶"这种没有目标时长的说法</b>：把它翻译成"缩短 20%"纯属瞎猜，
     * 改错行程比没改更糟。这种情况返回 false 并请用户给个具体时长。
     */
    private Map<String, Object> retimeByCommand(Trip trip, TripVersion currentVersion,
                                                List<Map<String, Object>> activities,
                                                ItineraryEditCommand cmd, String city) {
        if (cmd.getDurationMin() == null || cmd.getDurationMin() <= 0) {
            return fail(trip.getId(), "调整时间需要说清想要的时长，例如「故宫只留 1 小时」");
        }
        if (isBlank(cmd.getTargetName())) {
            return fail(trip.getId(), "调整时间需要说清改哪个景点");
        }
        int index = indexOfActivity(activities, cmd.getTargetName(), cmd.getDay());
        if (index < 0) {
            return fail(trip.getId(), "行程里没有找到「" + cmd.getTargetName() + "」");
        }
        Map<String, Object> target = activities.get(index);
        target.put("duration_min", cmd.getDurationMin());
        if (target.containsKey("durationMin")) {
            target.put("durationMin", cmd.getDurationMin());
        }
        LocalTime start = readStart(target);
        if (start != null) {
            LocalTime end = start.plusMinutes(cmd.getDurationMin());
            putEnd(target, end);
            putStart(target, start);
        }
        resequenceDayByTravel(activities, index);
        return commitVersion(trip, currentVersion, activities,
                "调整时长: " + nameOf(target) + " -> " + cmd.getDurationMin() + "分钟",
                "把 " + nameOf(target) + " 的时长调整为 " + cmd.getDurationMin() + " 分钟");
    }

    /**
     * 诊断一天安排得满不满，并给出<b>可执行</b>的减负建议（v1.43.0 功能 2B）。
     *
     * <p>用户说「太赶了」「第二天太满了」，以前只能回一句"请说清想要多长"——
     * 把该自己算的账推回给用户。这里把"赶"算成数字（几项、游览多久、路上多久、
     * 排到几点），再变成两条能直接落地的建议（删哪个、谁缩到多少分钟）。
     *
     * <p>刻意<b>不写新版本</b>：用户还没挑建议，什么都没定。返回
     * {@code success=false + diagnosed=true + suggestions}，由上层渲染成卡片；
     * 用户点一条建议（{@code applySuggestion}）才真的落地。
     *
     * <p>选天口径（按优先级）：① 用户说了第几天就听他的；② 用户点名了景点
     * （v1.45.0「故宫太赶了」）就看它所在那天；③ 都不成立才挑<b>占比最高</b>的一天
     * （{@link DayLoadRules#mostLoadedDay}），并如实告诉用户看的是哪天、为什么是这天。
     */
    /**
     * 把交通方式统一换成某一种（v1.46.0 ISSUE-061）：「把所有的交通都换成地铁」。
     *
     * <p>做法：给选中的每一段交通写 {@code forced_mode}，再全量重算邻接段 ——
     * {@link #applyLeg} 会尊重 forced_mode（真实路线请求按该模式发、估算也按该模式算、
     * 结果里写回该模式）。跨天交界段（多为回酒店/城际移动）与指定天以外的段一律不动。
     *
     * <p>forced_mode 留在新版本 JSON 里是<b>故意的</b>：它记录了用户的偏好，
     * 之后再删景点/换景点触发局部重算时，这段交通不会被悄悄改回默认的公交。
     */
    private Map<String, Object> transportByCommand(Trip trip, TripVersion currentVersion,
                                                   List<Map<String, Object>> activities,
                                                   ItineraryEditCommand cmd, String city) {
        String canonical = TransportModeRules.normalize(cmd.getNewName());
        if (canonical == null) {
            return fail(trip.getId(), "交通方式目前支持 地铁/公交、驾车/打车、步行、骑行，"
                    + "例如「把所有的交通都换成地铁」");
        }
        Integer day = cmd.getDay();
        java.util.Set<Integer> affectedDays = new java.util.LinkedHashSet<>();
        int legs = 0;
        for (int i = 0; i < activities.size() - 1; i++) {
            Map<String, Object> from = activities.get(i);
            Map<String, Object> to = activities.get(i + 1);
            int fromDay = numToInt(from.get("day"), 1);
            // 跨天交界段不动：那多半是回酒店或城际移动，「地铁」罩不住它
            if (fromDay != numToInt(to.get("day"), 1)) {
                continue;
            }
            if (day != null && fromDay != day) {
                continue;
            }
            from.put("forced_mode", canonical);
            affectedDays.add(fromDay);
            legs++;
        }
        if (legs == 0) {
            return fail(trip.getId(), day == null
                    ? "行程里没有可调整的交通段"
                    : "第 " + day + " 天没有可调整的交通段");
        }
        recomputeAllTravel(activities, city);
        // 交通时长变了，受影响当天的后续起点要顺延（与单点改动同一套口径）
        for (Integer d : affectedDays) {
            for (int i = 0; i < activities.size(); i++) {
                if (numToInt(activities.get(i).get("day"), 1) == d) {
                    resequenceDayByTravel(activities, i);
                    break;
                }
            }
        }
        String label = TransportModeRules.label(canonical);
        String scope = day == null ? "全程" : "第 " + day + " 天";
        return commitVersion(trip, currentVersion, activities,
                "交通方式改为 " + label + " (" + scope + ", " + legs + " 段)",
                "已把 " + scope + " " + legs + " 段交通都改成了" + label);
    }

    /** 全量重算所有邻接段：交通方式改稿是逐段动作，局部重算（单点两段）罩不住 */
    private void recomputeAllTravel(List<Map<String, Object>> activities, String city) {
        for (int i = 0; i < activities.size() - 1; i++) {
            applyLeg(activities.get(i), activities.get(i + 1), city);
        }
    }

    private Map<String, Object> diagnoseByCommand(Trip trip, List<Map<String, Object>> activities,
                                                  ItineraryEditCommand cmd) {
        // 用户点名说了景点（「故宫太赶了」）→ 就看它所在那天。
        // 以前只有"说了第几天"和"挑最满的一天"两条路，点名说了故宫却在汇报另一天的负荷，
        // 用户会觉得助手根本没听见他说的是什么。
        // 点名查找与"说了第几天"是两件独立的事：
        // E2E 抓到过 —— 说「第二天灵隐寺太赶了」时 day 已经给了，早先的写法只在
        // day 为空时才去按名字找，于是明明找得到也走进"行程里没有它"的分支，
        // 用户点名的景点被说成不存在。查找必须无条件做，只是**选天**才分优先级。
        String targetName = cmd.getTargetName();
        boolean named = targetName != null && !targetName.isBlank();
        Map<String, Object> namedAct = null;
        Integer dayOfTarget = null;
        if (named) {
            namedAct = findActivityByNameInVersion(activities, targetName);
            Object d = namedAct == null ? null : namedAct.get("day");
            if (d instanceof Number n) {
                dayOfTarget = n.intValue();
            }
        }
        boolean userPickedDay = cmd.getDay() != null || dayOfTarget != null;
        int day = userPickedDay
                ? (cmd.getDay() != null ? cmd.getDay() : dayOfTarget)
                : DayLoadRules.mostLoadedDay(activities);
        if (day < 0) {
            return fail(trip.getId(), "没能算出哪一天安排得最满");
        }
        List<Map<String, Object>> dayActs = DayLoadRules.ofDay(activities, day);
        if (dayActs.isEmpty()) {
            return fail(trip.getId(), "第 " + day + " 天还没有安排任何活动");
        }

        // 用户说了「下午太赶」就只算下午那几项的账；过滤后为空则退回全天
        String scope = null;
        if (cmd.getTimeOfDay() != null) {
            List<Map<String, Object>> part = DayLoadRules.ofTimeOfDay(dayActs, cmd.getTimeOfDay());
            if (!part.isEmpty()) {
                dayActs = part;
                scope = switch (cmd.getTimeOfDay()) {
                    case "morning" -> "上午";
                    case "afternoon" -> "下午";
                    default -> "晚上";
                };
            }
        }

        Map<String, Object> load = DayLoadRules.analyze(dayActs);
        List<Map<String, Object>> suggestions = DayLoadRules.suggestions(dayActs);
        StringBuilder head = new StringBuilder();
        if (named && namedAct == null) {
            // 点名了但行程里没有：如实说，别假装用户在问"最满的一天"
            head.append("行程里没有「").append(targetName).append("」，先看安排最满的这天。");
        } else if (dayOfTarget != null) {
            head.append("看了下「").append(targetName).append("」所在的这天。");
        } else if (!userPickedDay) {
            head.append("你没说哪天，看了下安排最满的这天。");
        }
        if (scope != null) {
            head.append("只算").append(scope).append("这一段的账。");
        }
        String diagnosis = head + DayLoadRules.describe(day, load);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", trip.getId());
        r.put("success", false); // 诊断本身不改行程
        r.put("diagnosed", true);
        r.put("day", day);
        r.put("level", load.get("level"));
        r.put("diagnosis", diagnosis);
        r.put("suggestions", suggestions);
        // 有建议就说清下一步；安排合理就只给结论（不劝删）
        r.put("message", suggestions.isEmpty() ? diagnosis : diagnosis + " 点下面一条建议，我就直接改。");
        log.info("行程诊断: tripId={}, day={}, level={}, 建议 {} 条",
                trip.getId(), day, load.get("level"), suggestions.size());
        return r;
    }

    /**
     * 把改动后的活动列表提交为新版本 —— 四类动作共用的唯一出口。
     *
     * <p>抽成唯一入口是为了让"改完忘了重建 routes / 忘了重算距离"在结构上不可能发生：
     * 任何人想落一版新行程都得走这里，而这里必然做完整套。
     */
    private Map<String, Object> commitVersion(Trip trip, TripVersion currentVersion,
                                              List<Map<String, Object>> activities,
                                              String feedback, String summary) {
        List<Map<String, Object>> newRoutes = buildRoutesFromActivities(activities);
        TripVersion newVersion = new TripVersion();
        newVersion.setId(UUID.randomUUID().toString().replace("-", ""));
        newVersion.setTripId(trip.getId());
        newVersion.setVersionNum(nextVersionNum(currentVersion,
                versionRepository.findLatestByTripId(trip.getId())));
        newVersion.setParentVersionId(currentVersion.getId());
        newVersion.setActivities(jsonUtils.toJson(activities));
        newVersion.setRoutes(jsonUtils.toJson(newRoutes));
        newVersion.setConflicts("[]");
        newVersion.setStats(currentVersion.getStats());
        newVersion.setFeedback(feedback);
        newVersion.setSolverMeta("{}");
        newVersion.setStatus("completed");
        versionRepository.insert(newVersion);

        trip.setCurrentVersionId(newVersion.getId());
        tripRepository.updateById(trip);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("tripId", trip.getId());
        result.put("newVersionId", newVersion.getId());
        result.put("versionNum", newVersion.getVersionNum());
        result.put("summary", summary);
        log.info("改稿落地: tripId={}, version={}, feedback={}", trip.getId(), newVersion.getVersionNum(), feedback);
        return result;
    }

    /** 按名字（+可选天）定位活动：先精确相等，再互为前缀（较短者 ≥ 2 字） */
    private int indexOfActivity(List<Map<String, Object>> activities, String name, Integer day) {
        if (activities == null || name == null || name.isBlank()) {
            return -1;
        }
        String want = name.trim();
        for (int i = 0; i < activities.size(); i++) {
            if (day != null && numToInt(activities.get(i).get("day"), 1) != day) {
                continue;
            }
            if (want.equals(nameOf(activities.get(i)))) {
                return i;
            }
        }
        for (int i = 0; i < activities.size(); i++) {
            if (day != null && numToInt(activities.get(i).get("day"), 1) != day) {
                continue;
            }
            String cur = nameOf(activities.get(i));
            if (cur.isEmpty()) {
                continue;
            }
            String shorter = cur.length() <= want.length() ? cur : want;
            String longer = cur.length() <= want.length() ? want : cur;
            if (shorter.length() >= 2 && longer.startsWith(shorter)) {
                return i;
            }
        }
        return -1;
    }

    private static int lastIndexOfDay(List<Map<String, Object>> activities, int day) {
        int last = -1;
        for (int i = 0; i < activities.size(); i++) {
            if (numToInt(activities.get(i).get("day"), 1) == day) {
                last = i;
            }
        }
        return last;
    }

    private static int lastDayOf(List<Map<String, Object>> activities) {
        int max = 1;
        for (Map<String, Object> a : activities) {
            max = Math.max(max, numToInt(a.get("day"), 1));
        }
        return max;
    }

    /**
     * 按当前列表顺序重排全局 seq（1..N）。
     *
     * <p>前端与拖拽落库都以 seq 为准。新增活动被插进当天中间后，必须让
     * seq 跟着落位一起更新，否则展示顺序会退化成"新活动总在当天最后"。
     */
    private static void resequenceSeq(List<Map<String, Object>> activities) {
        if (activities == null) {
            return;
        }
        for (int i = 0; i < activities.size(); i++) {
            activities.get(i).put("seq", i + 1);
        }
    }

    /** 新增活动的起始时间：接在当天最后一个活动之后；当天还没有安排则 09:00 */
    private static String nextStartAfter(List<Map<String, Object>> activities, int day) {
        int idx = lastIndexOfDay(activities, day);
        if (idx < 0) {
            return "09:00";
        }
        LocalTime end = readEnd(activities.get(idx));
        if (end == null) {
            return "09:00";
        }
        int travel = numToInt(firstNonBlank(activities.get(idx).get("travelDurationMin"), firstNonBlank(activities.get(idx).get("travel_duration_min"),
                activities.get(idx).get("travelTimeMin"))), 30);
        return clock(end.plusMinutes(Math.max(0, travel)));
    }

    /**
     * "当天第 position 项之前"在整表里的插入下标（position = 当天项数表示接在最后一项之后）。
     *
     * <p>当天没有活动时退化为整表末尾 —— 插到别的天前面只会更错。
     */
    private static int dayInsertIndex(List<Map<String, Object>> activities, int day, int position) {
        int seen = 0;
        for (int i = 0; i < activities.size(); i++) {
            if (numToInt(activities.get(i).get("day"), 1) != day) {
                continue;
            }
            if (seen == position) {
                return i;
            }
            seen++;
        }
        if (position <= 0) {
            return activities.size();
        }
        return lastIndexOfDay(activities, day) + 1;
    }

    /** 当天最后一项的结束时刻（HH:mm）；读不出时间时返回 null */
    private static String dayEndClock(List<Map<String, Object>> activities, int day) {
        int last = lastIndexOfDay(activities, day);
        if (last < 0) {
            return null;
        }
        Map<String, Object> act = activities.get(last);
        LocalTime end = readEnd(act);
        if (end != null) {
            return clock(end);
        }
        LocalTime start = readStart(act);
        if (start == null) {
            return null;
        }
        int dur = numToInt(firstNonBlank(act.get("durationMin"), act.get("duration_min")), 60);
        return clock(start.plusMinutes(dur <= 0 ? 60 : dur));
    }

    private static Map<String, Object> fail(String tripId, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", tripId);
        r.put("success", false);
        r.put("message", message);
        return r;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nameOf(Map<String, Object> act) {
        if (act == null) return "";
        Object v = act.get("poi_name");
        if (v == null) v = act.get("poiName");
        if (v == null) v = act.get("name");
        return v == null ? "" : String.valueOf(v);
    }

    private static Object num(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return 0; }
    }

    /**
     * 替换点邻接段重算：
     * - index>0：更新前驱 → 新活动 的 travel_*
     * - index<size-1：更新 新活动 → 后继 的 travel_*
     * 坐标：活动 lat/lng → 静态表 → 高德 geocode；路线：高德 route（失败则 Haversine×1.3 估算）
     */
    private void recomputeAdjacentTravel(List<Map<String, Object>> activities, int index, String city) {
        Map<String, Object> cur = activities.get(index);

        if (index > 0) {
            Map<String, Object> prev = activities.get(index - 1);
            applyLeg(prev, cur, city);
        }
        if (index < activities.size() - 1) {
            Map<String, Object> next = activities.get(index + 1);
            applyLeg(cur, next, city);
        }
    }

    /**
     * 替换后按真实路程时间顺延被影响当天的后续活动起点：
     * start_i ≥ end_{i-1} + travel_{i-1}（只后推不前拉）。
     */
    private void resequenceDayByTravel(List<Map<String, Object>> activities, int index) {
        if (activities == null || activities.isEmpty() || index < 0 || index >= activities.size()) {
            return;
        }
        int day = numToInt(activities.get(index).get("day"), 1);
        java.time.LocalTime prevEnd = null;
        int prevTravel = 0;
        for (Map<String, Object> a : activities) {
            if (numToInt(a.get("day"), 1) != day) continue;
            java.time.LocalTime start = readStart(a);
            if (start == null) continue;
            int dur = numToInt(firstNonBlank(a.get("durationMin"), a.get("duration_min")), 60);
            if (dur <= 0) dur = 60;
            java.time.LocalTime original = start;
            if (prevEnd != null) {
                java.time.LocalTime earliest = prevEnd.plusMinutes(Math.max(0, prevTravel));
                if (start.isBefore(earliest)) {
                    start = earliest;
                }
            }
            if (!start.equals(original)) {
                java.time.LocalTime end = start.plusMinutes(dur);
                putStart(a, start);
                putEnd(a, end);
                log.info("替换后顺延: {} {} -> {}", day, nameOf(a), clock(start));
            }
            prevEnd = start.plusMinutes(dur);
            prevTravel = numToInt(firstNonBlank(a.get("travelDurationMin"), firstNonBlank(a.get("travel_duration_min"), a.get("travelTimeMin"))), 0);
        }
    }

    private static Object firstNonBlank(Object a, Object b) {
        if (a != null && !String.valueOf(a).isBlank()) return a;
        return b;
    }

    /**
     * 读活动开始时刻。
     *
     * <p>真实版本 JSON 用 camelCase + ISO 时间（{@code scheduledStart: 2026-11-01T09:00:00}），
     * 而新增活动等旧路径写的是 snake_case + {@code HH:mm}。两种口径都要认，
     * 且 camelCase 优先 —— 它是前端实际渲染的字段，蛇形字段可能是历史遗留。
     */
    private static java.time.LocalTime readStart(Map<String, Object> act) {
        return parseClock(firstNonBlank(act.get("scheduledStart"),
                firstNonBlank(act.get("scheduled_start"), act.get("startTime"))));
    }

    /** 读活动结束时刻（口径同 {@link #readStart}） */
    private static java.time.LocalTime readEnd(Map<String, Object> act) {
        return parseClock(firstNonBlank(act.get("scheduledEnd"),
                firstNonBlank(act.get("scheduled_end"), act.get("endTime"))));
    }

    /** 写开始时刻：活动上有哪些字段就同步更新哪些，保持原有格式（ISO 仍写 ISO） */
    private static void putStart(Map<String, Object> act, java.time.LocalTime t) {
        putStart(act, t, null);
    }

    /** 写开始时刻，ISO 值的日期部分改为 {@code dayDate}（跨天交换时日期跟着天走） */
    private static void putStart(Map<String, Object> act, java.time.LocalTime t,
                                 java.time.LocalDate dayDate) {
        putClock(act, "scheduled_start", "scheduledStart", "startTime", t, dayDate);
    }

    /** 写结束时刻（口径同 {@link #putStart}） */
    private static void putEnd(Map<String, Object> act, java.time.LocalTime t) {
        putEnd(act, t, null);
    }

    /** 写结束时刻（口径同 {@link #putStart(Map, LocalTime, LocalDate)}） */
    private static void putEnd(Map<String, Object> act, java.time.LocalTime t,
                               java.time.LocalDate dayDate) {
        putClock(act, "scheduled_end", "scheduledEnd", "endTime", t, dayDate);
    }

    /**
     * 写邻接段字段：只更新活动上已经存在的口径，避免给真实数据额外造出 snake/camel 双份。
     * 两个口径都没有（新增活动）时才补 snake_case。
     */
    private static void putLeg(Map<String, Object> act, String snake, String camel, Object value) {
        boolean hasCamel = act.containsKey(camel);
        boolean hasSnake = act.containsKey(snake);
        if (hasCamel) {
            act.put(camel, value);
        }
        if (hasSnake) {
            act.put(snake, value);
        }
        if (!hasCamel && !hasSnake) {
            act.put(snake, value);
        }
    }

    /**
     * 按活动已有字段同步写时间，沿用原值的格式：
     * ISO 时间（{@code 2026-11-01T09:00:00}）继续写 ISO，{@code HH:mm} 继续写 HH:mm。
     * 一个字段都没有时补 snake_case（前端归一化会把它变成 camelCase）。
     */
    private static void putClock(Map<String, Object> act, String snake, String camel,
                                 String alias, java.time.LocalTime t, java.time.LocalDate dayDate) {
        boolean wrote = false;
        for (String key : List.of(camel, snake, alias)) {
            Object cur = act.get(key);
            if (cur == null || String.valueOf(cur).isBlank()) {
                continue;
            }
            act.put(key, clockLike(String.valueOf(cur), t, dayDate));
            wrote = true;
        }
        if (!wrote) {
            act.put(snake, clock(t));
        }
    }

    /**
     * 按既有时间值的格式输出新时刻：ISO 沿用/替换日期部分，纯时间输出 HH:mm。
     *
     * @param dayDate 非空时 ISO 值改用这个日期（跨天交换），为空则保留原日期
     */
    private static String clockLike(String existing, java.time.LocalTime t,
                                    java.time.LocalDate dayDate) {
        int tIdx = existing.indexOf('T');
        if (tIdx >= 0) {
            String date = dayDate != null ? dayDate.toString() : existing.substring(0, tIdx);
            return date + "T" + clock(t) + ":00";
        }
        return clock(t);
    }

    private static int numToInt(Object v, int dft) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return dft;
        }
    }

    /** 解析时间点：支持 {@code HH:mm}、{@code HH:mm:ss}、ISO datetime（真实版本数据） */
    private static java.time.LocalTime parseClock(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        int tIdx = s.indexOf('T');
        if (tIdx >= 0) {
            s = s.substring(tIdx + 1);
        }
        if (s.length() > 8) {
            s = s.substring(0, 8);
        }
        try {
            return java.time.LocalTime.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static String clock(java.time.LocalTime t) {
        return t.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    /** 计算 from→next 一段，写入 from 的 travel_distance_km / travel_duration_min / transport_mode */
    private void applyLeg(Map<String, Object> from, Map<String, Object> to, String city) {
        double[] a = resolveCoord(from, city);
        double[] b = resolveCoord(to, city);
        if (a == null || b == null) {
            log.warn("邻接段坐标缺失，跳过重算: {} → {}", nameOf(from), nameOf(to));
            return;
        }

        double straightKm = GeoUtils.distanceKm(a[0], a[1], b[0], b[1]);
        double roadKm = Math.round(straightKm * 1.3 * 10.0) / 10.0;
        int minutes = Math.max(5, (int) Math.ceil(straightKm / 20.0 * 60.0));
        String mode = straightKm < 1.0 ? "walk" : "transit";

        // 用户明确指定过交通方式（transportByCommand 写入的 forced_mode）→ 一票优先。
        // 否则这里算出的默认/真实路线返回的模式都会把它覆盖掉，「换成地铁」就不生效。
        Object forced = from.get("forced_mode");
        boolean forcedMode = forced != null && !String.valueOf(forced).isBlank();
        if (forcedMode) {
            mode = String.valueOf(forced);
        }

        // 优先真实路网（plan-service → 高德）
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("originLat", a[0]);
            body.put("originLng", a[1]);
            body.put("destLat", b[0]);
            body.put("destLng", b[1]);
            body.put("mode", mode);
            if (city != null) body.put("city", city);
            ApiResponse<Map<String, Object>> resp = planMapClient.route(body);
            Map<String, Object> data = resp != null ? resp.getData() : null;
            if (data != null && Boolean.TRUE.equals(data.get("success"))) {
                Object dist = data.get("distance"); // 米
                Object dur = data.get("duration");  // 秒
                Object m = data.get("mode");
                if (dist instanceof Number n && n.doubleValue() > 0) {
                    roadKm = Math.round(n.doubleValue() / 1000.0 * 10.0) / 10.0;
                }
                if (dur instanceof Number n && n.intValue() > 0) {
                    minutes = (int) Math.ceil(n.doubleValue() / 60.0);
                }
                // 用户指定了方式就不再被路线接口的返回覆盖（接口可能回 "transit" 之类的通用值）
                if (!forcedMode && m != null && !String.valueOf(m).isBlank()) {
                    mode = String.valueOf(m);
                }
                log.info("邻接段真实路线: {}→{} {}km {}min {}", nameOf(from), nameOf(to), roadKm, minutes, mode);
            } else {
                log.warn("邻接段路线接口失败，使用直线×1.3: {}→{}", nameOf(from), nameOf(to));
            }
        } catch (Exception e) {
            log.warn("邻接段路线调用异常，使用直线×1.3: {}→{} - {}", nameOf(from), nameOf(to), e.getMessage());
        }

        putLeg(from, "travel_distance_km", "travelDistanceKm", roadKm);
        putLeg(from, "travel_duration_min", "travelDurationMin", minutes);
        putLeg(from, "transport_mode", "transportMode", mode);
        if (from.containsKey("transportToNext")) from.put("transportToNext", mode);
    }

    /** 解析活动坐标 [lat,lng]：lat/lng 字段 → 静态表 → 高德 geocode（剥离餐次前缀） */
    private double[] resolveCoord(Map<String, Object> act, String city) {
        try {
            Object lat = act.get("lat");
            Object lng = act.get("lng");
            if (lat != null && lng != null) {
                double la = Double.parseDouble(String.valueOf(lat));
                double lo = Double.parseDouble(String.valueOf(lng));
                if (Double.isFinite(la) && Double.isFinite(lo) && (la != 0 || lo != 0)) {
                    return new double[]{la, lo};
                }
            }
        } catch (Exception ignored) {}

        String name = nameOf(act);
        if (name != null && !name.isEmpty()) {
            double[] staticC = PLACE_COORDS.get(name);
            if (staticC == null) {
                String geoName = name.replaceFirst("^(早餐|午餐|晚餐|早饭|午饭|晚饭|夜宵)[·・\\.\\-—_\\s]+", "");
                staticC = PLACE_COORDS.get(geoName);
            }
            if (staticC != null) {
                act.put("lat", staticC[0]);
                act.put("lng", staticC[1]);
                return staticC;
            }
            String geoName = name.replaceFirst("^(早餐|午餐|晚餐|早饭|午饭|晚饭|夜宵)[·・\\.\\-—_\\s]+", "");
            try {
                Map<String, Object> body = new HashMap<>();
                body.put("query", geoName);
                if (city != null && !city.isEmpty()) body.put("city", city);
                body.put("source", "amap");
                ApiResponse<Map<String, Object>> resp = planMapClient.geocode(body);
                Map<String, Object> data = resp != null ? resp.getData() : null;
                if (data != null) {
                    Object la = data.get("lat");
                    Object lo = data.get("lng");
                    if (la != null && lo != null) {
                        double lat = Double.parseDouble(String.valueOf(la));
                        double lng = Double.parseDouble(String.valueOf(lo));
                        if (Double.isFinite(lat) && Double.isFinite(lng) && (lat != 0 || lng != 0)) {
                            act.put("lat", lat);
                            act.put("lng", lng);
                            return new double[]{lat, lng};
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("geocode失败: {} - {}", geoName, e.getMessage());
            }
        }
        return null;
    }

    /** 由活动列表重建 routes（与 TripService.buildRoutesFromActivities 字段对齐） */
    private List<Map<String, Object>> buildRoutesFromActivities(List<Map<String, Object>> activities) {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (int i = 0; i < activities.size() - 1; i++) {
            Map<String, Object> from = activities.get(i);
            Map<String, Object> to = activities.get(i + 1);
            Map<String, Object> route = new LinkedHashMap<>();
            route.put("from", nameOf(from));
            route.put("to", nameOf(to));
            Object mode = from.getOrDefault("transport_mode",
                    from.getOrDefault("transportToNext",
                            from.getOrDefault("transportMode", "transit")));
            route.put("mode", mode);
            Object dist = from.getOrDefault("travel_distance_km",
                    from.getOrDefault("travelDistanceKm", 0.0));
            route.put("distance_km", dist);
            Integer durMin = from.get("travelDurationMin") instanceof Number n0
                    ? n0.intValue()
                    : from.get("travel_duration_min") instanceof Number n
                    ? n.intValue()
                    : 0;
            route.put("duration_min", durMin);
            if (from.get("lat") != null && from.get("lng") != null) {
                route.put("from_lat", from.get("lat"));
                route.put("from_lng", from.get("lng"));
            }
            if (to.get("lat") != null && to.get("lng") != null) {
                route.put("to_lat", to.get("lat"));
                route.put("to_lng", to.get("lng"));
            }
            routes.add(route);
        }
        return routes;
    }

    /**
     * 查找备选项
     */
    private List<ActivityAlternative> findAlternatives(Activity original, String city, int limit, double radiusKm,
                                                      List<Map<String, Object>> versionActivities) {
        List<ActivityAlternative> alternatives = new ArrayList<>();

        // 1. 从城市景点库获取同类型景点
        List<Map<String, Object>> cityPlaces = CITY_ATTRACTIONS.getOrDefault(city, List.of());
        String originalType = original.getActivityType() != null ? original.getActivityType() : "scenic";

        // 获取相似类型
        List<String> similarTypes = TYPE_SIMILARITY.getOrDefault(originalType, List.of(originalType));

        // 2. 从 TripVersion JSON 获取已在行程中的景点名称
        Set<String> existingNames = new HashSet<>();
        if (versionActivities != null) {
            for (Map<String, Object> a : versionActivities) {
                String n = nameOf(a);
                if (!n.isEmpty()) existingNames.add(n);
            }
        }

        String originalName = original.getPoiName() != null ? original.getPoiName() : "";

        for (Map<String, Object> place : cityPlaces) {
            String name = (String) place.get("name");
            String type = (String) place.get("type");

            // 跳过原景点
            if (name.equals(originalName)) {
                continue;
            }

            // 跳过已在行程中的景点
            if (existingNames.contains(name)) {
                continue;
            }

            // 检查类型相似度
            if (!similarTypes.contains(type)) {
                continue;
            }

            // 创建备选项（附带与原景点距离/时长）
            Integer distM = calculateDistance(original, name, city);
            Integer travelMin = distM == null ? null
                    : Math.max(5, (int) Math.ceil(distM / 1000.0 / 20.0 * 60.0));
            ActivityAlternative alternative = ActivityAlternative.builder()
                    .id(UUID.randomUUID().toString().replace("-", ""))
                    .name(name)
                    .type(type)
                    .reason(generateRecommendReason(name, type, originalName))
                    .durationMin((Integer) place.get("duration"))
                    .priority("recommended")
                    .rating((Number) place.get("rating") != null ? ((Number) place.get("rating")).doubleValue() : 4.5)
                    .distanceFromOriginalMeters(distM)
                    .travelTimeFromOriginalMin(travelMin)
                    .source("ai_suggest")
                    .tags(List.of(city, type))
                    .build();

            alternatives.add(alternative);

            if (alternatives.size() >= limit) {
                break;
            }
        }

        // 3. 如果备选项不足，补充其他类型景点
        if (alternatives.size() < limit) {
            for (Map<String, Object> place : cityPlaces) {
                String name = (String) place.get("name");
                String type = (String) place.get("type");

                if (name.equals(originalName) || existingNames.contains(name)) {
                    continue;
                }

                boolean alreadyAdded = alternatives.stream()
                        .anyMatch(a -> a.getName().equals(name));
                if (alreadyAdded) {
                    continue;
                }

                Integer distM2 = calculateDistance(original, name, city);
                Integer travelMin2 = distM2 == null ? null
                        : Math.max(5, (int) Math.ceil(distM2 / 1000.0 / 20.0 * 60.0));
                ActivityAlternative alternative = ActivityAlternative.builder()
                        .id(UUID.randomUUID().toString().replace("-", ""))
                        .name(name)
                        .type(type)
                        .reason("热门景点推荐")
                        .durationMin((Integer) place.get("duration"))
                        .priority("optional")
                        .rating(((Number) place.get("rating")).doubleValue())
                        .distanceFromOriginalMeters(distM2)
                        .travelTimeFromOriginalMin(travelMin2)
                        .source("ai_suggest")
                        .tags(List.of(city, type))
                        .build();

                alternatives.add(alternative);

                if (alternatives.size() >= limit) {
                    break;
                }
            }
        }

        return alternatives;
    }

    /**
     * 生成推荐理由
     */
    private String generateRecommendReason(String name, String type, String originalName) {
        if (originalName == null || originalName.isEmpty()) {
            originalName = "当前景点";
        }
        Map<String, String> reasons = Map.of(
                "scenic", "与" + originalName + "同类型的热门景点",
                "museum", "文化类景点，适合深度游",
                "temple", "历史文化景点，值得一游",
                "shopping", "购物休闲好去处",
                "park", "自然风光，放松身心",
                "restaurant", "特色美食推荐"
        );
        return reasons.getOrDefault(type, "热门景点推荐");
    }

    /**
     * 计算原景点 → 目标景点 直线距离（米），基于静态坐标表；无坐标返回 null
     */
    private Integer calculateDistance(Activity original, String targetName, String city) {
        Map<String, Object> from = new HashMap<>();
        if (original != null && original.getPoiName() != null) from.put("poi_name", original.getPoiName());
        Map<String, Object> to = new HashMap<>();
        if (targetName != null) to.put("poi_name", targetName);
        double[] a = resolveCoord(from, city);
        double[] b = resolveCoord(to, city);
        if (a == null || b == null) return null;
        return (int) Math.round(GeoUtils.distance(a[0], a[1], b[0], b[1]));
    }

    /**
     * 计算交通时间（分钟）：直线距离 / 20km/h（公交均速），最少 5 分钟
     */
    private Integer calculateTravelTime(Activity original, String targetName, String city) {
        Integer meters = calculateDistance(original, targetName, city);
        if (meters == null || meters <= 0) return null;
        double km = meters / 1000.0;
        return Math.max(5, (int) Math.ceil(km / 20.0 * 60.0));
    }

    /**
     * 从行程中提取城市（排除路名误判）
     */
    private String extractCityFromTrip(Trip trip) {
        if (trip.getRawInput() != null) {
            String city = com.tripplanner.common.util.CityOwnershipUtils.extractCity(trip.getRawInput());
            if (city != null && !city.isBlank()) {
                return city;
            }
        }
        return null;
    }
}
