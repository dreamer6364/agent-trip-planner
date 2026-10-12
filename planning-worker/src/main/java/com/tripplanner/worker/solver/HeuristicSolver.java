package com.tripplanner.worker.solver;

import com.tripplanner.worker.dto.SolverResult;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.PlanningProblem;
import com.tripplanner.worker.solver.model.TravelMatrix;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 启发式求解器
 * 适用于 >15 个活动的大规模问题
 * 算法：贪心构造 -> 局部搜索 (2-opt, relocate, insert) -> 模拟退火
 */
@Slf4j
@Component
public class HeuristicSolver {

    private static final int MAX_ITERATIONS = 1000;
    private static final double INITIAL_TEMPERATURE = 100.0;
    private static final double COOLING_RATE = 0.995;
    private static final int MIN_ITERATIONS_PER_TEMP = 10;
    private static final Random RANDOM = new Random();

    /** Solomon 配置缺失或 <=0 时使用的默认时间预算（秒） */
    private static final int DEFAULT_MAX_TIME_SECONDS = 30;

    /**
     * 活动的**原始**时间窗。
     *
     * <p>求解过程中 {@code ActivityVar.earliestMin/latestMin} 会被复写成"排定时刻"
     * （{@code earliestMin = 开始}、{@code latestMin = 结束}），于是这两个字段同时承担
     * "时间窗"和"排定时刻"两种语义。试算 2-opt / relocate 时如果直接读当前值，重算结果
     * 就会依赖上一次排定的顺序，换序再也换不动。因此必须在求解开始前把原始窗口快照下来。
     */
    private record TimeWindow(int earliestMin, int latestMin) {}

    /**
     * 求解大规模规划问题
     */
    public SolverResult solve(PlanningProblem problem) {
        log.info("启动启发式求解: tripId={}, activities={}", 
                problem.getTripId(), problem.getActivities().size());

        long startTime = System.currentTimeMillis();
        // ISSUE-033：局部搜索与模拟退火共用同一个 wall-clock 截止时间，
        // 与 SolverConfig.maxTimeSeconds 对齐。原实现里模拟退火只按降温曲线收敛
        // （约 1378 个温度档 × 10 次邻域 = 上万次 O(n^3) 试算），与 30s 配置完全脱节。
        long deadline = startTime + timeBudgetMs(problem);

        // 1. 贪心构造初始解
        Solution solution = greedyConstruct(problem);
        log.debug("贪心构造完成: scheduled={}, objective={}", 
                solution.getScheduled().size(), solution.getObjective());

        // 2. 局部搜索优化
        solution = localSearch(solution, problem, deadline);
        log.debug("局部搜索完成: scheduled={}, objective={}", 
                solution.getScheduled().size(), solution.getObjective());

        // 3. 模拟退火跳出局部最优
        solution = simulatedAnnealing(solution, problem, deadline);
        log.debug("模拟退火完成: scheduled={}, objective={}", 
                solution.getScheduled().size(), solution.getObjective());

        long solveTimeMs = System.currentTimeMillis() - startTime;
        
        // 4. 转换为 SolverResult
        List<ActivityVar> scheduled = solution.getScheduled();
        List<ActivityVar> unscheduled = solution.getUnscheduled();

        Map<String, Object> stats = Map.of(
                "scheduledCount", scheduled.size(),
                "unscheduledCount", unscheduled.size(),
                "totalDurationMin", scheduled.stream().mapToInt(ActivityVar::getPreferredDurationMin).sum(),
                "solveTimeMs", solveTimeMs,
                "objectiveValue", solution.getObjective(),
                "algorithm", "HEURISTIC",
                "timeBudgetExceeded", System.currentTimeMillis() >= deadline
        );

        return SolverResult.success(scheduled, unscheduled, stats, solveTimeMs);
    }

    /**
     * 求解时间预算（毫秒）。取自 {@code SolverConfig.maxTimeSeconds}，缺失或非法值回退 30 秒。
     */
    private long timeBudgetMs(PlanningProblem problem) {
        PlanningProblem.SolverConfig cfg = problem == null ? null : problem.getSolverConfig();
        int seconds = cfg == null ? DEFAULT_MAX_TIME_SECONDS : cfg.getMaxTimeSeconds();
        if (seconds <= 0) {
            seconds = DEFAULT_MAX_TIME_SECONDS;
        }
        return seconds * 1000L;
    }

    /**
     * 贪心构造初始解
     * 按优先级降序，依次插入最佳位置
     */
    private Solution greedyConstruct(PlanningProblem problem) {
        Solution solution = new Solution(problem);
        
        // 按优先级排序：must > recommended > optional
        List<ActivityVar> sortedActivities = problem.getActivities().stream()
                .sorted(Comparator
                        .comparingInt((ActivityVar a) -> a.isMustVisit() ? 0 : (a.getPriorityWeight() >= 50 ? 1 : 2))
                        .thenComparingInt(a -> a.getSeq())
                )
                .collect(Collectors.toList());

        for (ActivityVar act : sortedActivities) {
            if (act.isTransit() || act.isBuffer()) {
                // 交通/缓冲活动直接加入
                solution.addScheduled(act);
                continue;
            }
            
            // 尝试插入最佳位置
            boolean inserted = tryInsertBest(solution, act, problem.getTravelMatrix());
            if (!inserted) {
                solution.addUnscheduled(act);
            }
        }
        
        return solution;
    }

    /**
     * 尝试在最佳位置插入活动
     */
    private boolean tryInsertBest(Solution solution, ActivityVar act, TravelMatrix travelMatrix) {
        int bestPos = -1;
        int bestStart = -1;
        double bestDelta = Double.NEGATIVE_INFINITY;
        
        List<ActivityVar> current = solution.getScheduled();
        
        // 尝试所有可能的插入位置 (包括开头和结尾)
        for (int pos = 0; pos <= current.size(); pos++) {
            int earliest = act.getEarliestMin();
            // 最晚开始时刻 = 最晚结束 - 时长（与 end 上界分开判断，原实现混用导致精确贴合窗口永不可行）
            int latestStart = act.getLatestMin() - act.getPreferredDurationMin();

            int prevEnd = (pos > 0) ? current.get(pos - 1).getLatestMin() : act.getEarliestMin();
            int nextStart = (pos < current.size()) ? current.get(pos).getEarliestMin() : act.getLatestMin();

            int travelFromPrev = (pos > 0) ? travelMatrix.getTravelTime(
                    current.get(pos - 1).getSeq(), act.getSeq(), act.getTransportMode()) : 0;
            int travelToNext = (pos < current.size()) ? travelMatrix.getTravelTime(
                    act.getSeq(), current.get(pos).getSeq(),
                    current.get(pos).getTransportMode()) : 0;

            int feasibleStart = Math.max(earliest, prevEnd + travelFromPrev);
            // 结束上界：插入中间为下一活动开始减在途时间；末尾为本活动最晚结束
            int endLimit = (pos < current.size()) ? (nextStart - travelToNext) : act.getLatestMin();

            if (feasibleStart <= latestStart && feasibleStart + act.getPreferredDurationMin() <= endLimit) {
                // 可行，计算目标函数增量
                double delta = calculateInsertionDelta(solution, act, pos, feasibleStart, travelMatrix);
                if (delta > bestDelta) {
                    bestDelta = delta;
                    bestPos = pos;
                    bestStart = feasibleStart;
                }
            }
        }
        
        if (bestPos >= 0) {
            // 插入
            ActivityVar scheduled = act.toBuilder()
                    .earliestMin(bestStart)
                    .latestMin(bestStart + act.getPreferredDurationMin())
                    .build();
            solution.insertScheduled(bestPos, scheduled);
            return true;
        }
        return false;
    }

    /**
     * 局部搜索
     */
    private Solution localSearch(Solution solution, PlanningProblem problem, long deadline) {
        TravelMatrix tm = problem.getTravelMatrix();
        boolean improved = true;
        int iter = 0;
        
        while (improved && iter < MAX_ITERATIONS) {
            if (System.currentTimeMillis() >= deadline) {
                log.info("局部搜索到达时间预算上限，提前结束: iter={}", iter);
                break;
            }
            improved = false;
            iter++;
            
            // 2-opt 交换
            if (tryTwoOpt(solution, tm)) {
                improved = true;
                continue;
            }
            
            // 重新定位单个活动
            if (tryRelocate(solution, tm)) {
                improved = true;
                continue;
            }
            
            // 尝试插入未安排的活动
            if (tryInsertUnscheduled(solution, problem)) {
                improved = true;
            }
        }
        
        log.debug("局部搜索迭代 {} 次", iter);
        return solution;
    }

    /**
     * 2-opt 交换：反转 [i+1, j] 区段以消除路径交叉。
     *
     * <p><b>ISSUE-033</b>：原实现取 {@code solution.getScheduled()} 的防御性拷贝后只反转副本、
     * 从不 {@code setScheduled} 写回，顺序改进 100% 丢失；而紧接着的
     * {@code recomputeSchedule} 会把"试算顺序"的时刻 {@code set} 回共享的 ActivityVar
     * （浅拷贝，就是 solution 里那批对象），于是**按反转顺序算出的时刻被贴回原顺序的活动**，
     * 行程时间自相矛盾；返回值又恒为 {@code true}，localSearch 因此反复 {@code continue}
     * 空转到 MAX_ITERATIONS。
     *
     * <p>现实现：试算全程不碰入参（{@link #recomputeSchedule} 返回新对象），
     * 只有确认总在途时间真的下降才写回并返回 {@code true}。
     *
     * @return 是否找到了严格更优的 2-opt 邻域解并已写回
     */
    private boolean tryTwoOpt(Solution solution, TravelMatrix tm) {
        List<ActivityVar> seq = solution.getScheduled();
        if (seq.size() < 4) return false;

        int baseTravel = totalTravel(seq, tm);
        List<ActivityVar> bestSeq = null;
        int bestTravel = baseTravel;

        for (int i = 0; i < seq.size() - 1; i++) {
            for (int j = i + 2; j < seq.size(); j++) {
                List<ActivityVar> candidate = new ArrayList<>(seq);
                Collections.reverse(candidate.subList(i + 1, j + 1));
                List<ActivityVar> timed = recomputeSchedule(candidate, tm, solution);
                if (timed == null) {
                    continue;   // 反转后有活动超出原始时间窗
                }
                int travel = totalTravel(timed, tm);
                if (travel < bestTravel) {
                    bestTravel = travel;
                    bestSeq = timed;
                }
            }
        }

        if (bestSeq == null) return false;
        solution.setScheduled(bestSeq);
        log.debug("2-opt 生效: 在途 {} -> {} 分钟", baseTravel, bestTravel);
        return true;
    }

    /**
     * 重新定位单个活动。
     *
     * <p><b>ISSUE-033</b>：原实现只要 {@code tryInsertAt} 判定"能插进去"就返回 {@code true}，
     * 并不比较在途时间 —— 活动数不变时目标函数（优先级权重之和）也完全不变，
     * 于是这个"改进"是假的，localSearch 同样会空转到 MAX_ITERATIONS。
     * 现在只在总在途时间严格下降时才接受，并且重算整段时刻后再写回。
     */
    private boolean tryRelocate(Solution solution, TravelMatrix tm) {
        List<ActivityVar> seq = solution.getScheduled();
        int baseTravel = totalTravel(seq, tm);
        
        for (int i = 0; i < seq.size(); i++) {
            ActivityVar act = seq.get(i);
            if (act.isTransit() || act.isBuffer()) continue;
            
            // 移除
            List<ActivityVar> tempSeq = new ArrayList<>(seq);
            tempSeq.remove(i);
            TimeWindow window = solution.baseWindow(act);
            
            // 尝试插入其他位置
            for (int pos = 0; pos <= tempSeq.size(); pos++) {
                if (pos == i) continue;
                
                if (!tryInsertAt(tempSeq, act, window, pos, tm)) {
                    continue;
                }
                // 试算整段时刻（纯函数，不污染入参）
                List<ActivityVar> timed = recomputeSchedule(tempSeq, tm, solution);
                if (timed != null && totalTravel(timed, tm) < baseTravel) {
                    solution.setScheduled(timed);
                    log.debug("relocate 生效: 在途 {} -> {} 分钟", baseTravel, totalTravel(timed, tm));
                    return true;
                }
                // 回滚这次试插入，继续试下一个位置
                tempSeq.remove(pos);
            }
        }
        return false;
    }

    /**
     * 尝试插入未安排的活动
     */
    private boolean tryInsertUnscheduled(Solution solution, PlanningProblem problem) {
        List<ActivityVar> unscheduled = solution.getUnscheduled();
        
        for (ActivityVar act : unscheduled) {
            if (tryInsertBest(solution, act, problem.getTravelMatrix())) {
                solution.removeUnscheduled(act);
                return true;
            }
        }
        return false;
    }

    /**
     * 模拟退火
     */
    private Solution simulatedAnnealing(Solution solution, PlanningProblem problem, long deadline) {
        TravelMatrix tm = problem.getTravelMatrix();
        Solution current = solution.copy();
        Solution best = solution.copy();
        double temperature = INITIAL_TEMPERATURE;
        
        outer:
        while (temperature > 0.1) {
            for (int i = 0; i < MIN_ITERATIONS_PER_TEMP; i++) {
                // ISSUE-033：温度曲线要 1378 档才降到 0.1，每档 10 次邻域试算 ——
                // 与 maxTimeSeconds 完全脱节。这里补上 wall-clock 上限。
                if (System.currentTimeMillis() >= deadline) {
                    log.info("模拟退火到达时间预算上限，提前结束: temperature={}", String.format("%.3f", temperature));
                    break outer;
                }
                
                Solution neighbor = current.copy();
                
                // 随机邻域操作
                int op = RANDOM.nextInt(3);
                switch (op) {
                    case 0 -> tryTwoOpt(neighbor, tm);
                    case 1 -> tryRelocate(neighbor, tm);
                    case 2 -> tryInsertUnscheduled(neighbor, problem);
                }
                
                double currentObj = current.getObjective();
                double neighborObj = neighbor.getObjective();
                double delta = neighborObj - currentObj;
                
                if (delta > 0 || Math.random() < Math.exp(delta / temperature)) {
                    current = neighbor;
                    if (neighborObj > best.getObjective()) {
                        best = neighbor.copy();
                    }
                }
            }
            temperature *= COOLING_RATE;
        }
        
        return best;
    }

    // ===== 辅助方法 =====

    /**
     * 按给定顺序重算每个活动的开始 / 结束时刻。
     *
     * <p><b>ISSUE-033</b>：原实现直接 {@code act.setEarliestMin(start)}，而入参 seq 是
     * {@code solution.scheduled} 的**浅拷贝** —— 里面装的是 solution（以及
     * {@code problem.getActivities()}，transit/buffer 是按引用加入的）里那批同一个对象。
     * 于是任何一次"试算"都会把试算顺序的时刻写进共享对象，即使这次试算最终被放弃。
     *
     * <p>现改为纯函数：返回**新对象**列表，入参一个字段都不动；时间窗一律取
     * {@link Solution#baseWindow} 快照的原始值，保证重算结果与当前排定顺序无关。
     *
     * @param seq 试算顺序
     * @return 排好时刻的新序列；任一活动超出原始时间窗则返回 {@code null} 表示该顺序不可行
     */
    private List<ActivityVar> recomputeSchedule(List<ActivityVar> seq, TravelMatrix tm, Solution solution) {
        if (seq.isEmpty()) return new ArrayList<>();
        
        List<ActivityVar> out = new ArrayList<>(seq.size());
        int currentTime = solution.baseWindow(seq.get(0)).earliestMin();
        
        for (int k = 0; k < seq.size(); k++) {
            ActivityVar act = seq.get(k);
            int travel = (k > 0) ? tm.getTravelTime(seq.get(k-1).getSeq(), act.getSeq(), act.getTransportMode()) : 0;
            TimeWindow window = solution.baseWindow(act);
            int start = Math.max(currentTime + travel, window.earliestMin());
            int end = start + act.getPreferredDurationMin();
            
            if (end > window.latestMin()) return null;
            out.add(act.toBuilder().earliestMin(start).latestMin(end).build());
            currentTime = end;
        }
        return out;
    }

    /**
     * 序列的总在途时间 —— 2-opt / relocate 真正的优化目标。
     * 目标函数 {@link Solution#getObjective} 只累加优先级权重，与顺序无关，
     * 无法用来判断换序是否更优。
     */
    private int totalTravel(List<ActivityVar> seq, TravelMatrix tm) {
        int total = 0;
        for (int k = 1; k < seq.size(); k++) {
            total += tm.getTravelTime(seq.get(k - 1).getSeq(), seq.get(k).getSeq(),
                    seq.get(k).getTransportMode());
        }
        return total;
    }

    private boolean tryInsertAt(List<ActivityVar> seq, ActivityVar act, TimeWindow window, int pos, TravelMatrix tm) {
        int prevEnd = (pos > 0) ? seq.get(pos - 1).getLatestMin() : window.earliestMin();
        int nextStart = (pos < seq.size()) ? seq.get(pos).getEarliestMin() : window.latestMin();
        
        int travelFromPrev = (pos > 0) ? tm.getTravelTime(seq.get(pos - 1).getSeq(), act.getSeq(), act.getTransportMode()) : 0;
        int travelToNext = (pos < seq.size()) ? tm.getTravelTime(act.getSeq(), seq.get(pos).getSeq(), seq.get(pos).getTransportMode()) : 0;
        
        // 用原始时间窗而不是"上一次排定的时刻"：排定后 latestMin 已被缩成"结束时刻"，
        // 拿它当窗口上界会让活动只能原地不动，relocate 永远找不到改进。
        int feasibleStart = Math.max(window.earliestMin(), prevEnd + travelFromPrev);
        int feasibleEnd = Math.min(window.latestMin(), nextStart - travelToNext);
        
        if (feasibleStart + act.getPreferredDurationMin() <= feasibleEnd) {
            ActivityVar scheduled = act.toBuilder()
                    .earliestMin(feasibleStart)
                    .latestMin(feasibleStart + act.getPreferredDurationMin())
                    .build();
            seq.add(pos, scheduled);
            return true;
        }
        return false;
    }

    private double calculateInsertionDelta(Solution solution, ActivityVar act, int pos, int start, TravelMatrix tm) {
        double delta = act.getPriorityWeight();
        
        List<ActivityVar> current = solution.getScheduled();
        
        // Travel time penalty
        if (pos > 0) {
            int travel = tm.getTravelTime(current.get(pos - 1).getSeq(), act.getSeq(), act.getTransportMode());
            delta -= 0.15 * travel;
        }
        if (pos < current.size()) {
            int travel = tm.getTravelTime(act.getSeq(), current.get(pos).getSeq(), current.get(pos).getTransportMode());
            delta -= 0.15 * travel;
        }
        
        // Meal time window bonus
        if ("meal".equals(act.getType())) {
            // ISSUE-014：生成的餐次名是中文（"午餐"/"晚餐"），原来只匹配 breakfast/lunch/dinner
            // 三个英文子串 —— 中文名永远匹配不上，餐次恒走 -300 惩罚分支，等于"排餐次有罪"。
            // 名称里没有线索时（有些餐次名是店名，如"老北京炸酱面"）再按所处时间窗判定。
            String name = act.getName() == null ? "" : act.getName();
            String lower = name.toLowerCase();
            boolean breakfast = lower.contains("breakfast") || name.contains("早餐") || name.contains("早饭");
            boolean lunch = lower.contains("lunch") || name.contains("午餐") || name.contains("午饭") || name.contains("中餐");
            boolean dinner = lower.contains("dinner") || lower.contains("supper")
                    || name.contains("晚餐") || name.contains("晚饭");

            if (breakfast && start >= 7 * 60 && start <= 9 * 60) delta += 200;
            else if (lunch && start >= 11 * 60 + 30 && start <= 13 * 60) delta += 200;
            else if (dinner && start >= 17 * 60 && start <= 19 * 60) delta += 200;
            else if (!breakfast && !lunch && !dinner
                    && ((start >= 7 * 60 && start <= 9 * 60)
                     || (start >= 11 * 60 + 30 && start <= 13 * 60)
                     || (start >= 17 * 60 && start <= 19 * 60))) delta += 200;
            else delta -= 300;
        }
        
        // Time window tightness bonus (closer to preferred = better)
        int duration = act.getPreferredDurationMin();
        if (duration > 0) {
            delta += Math.min(50, 200.0 / duration);
        }
        
        return delta;
    }

    /**
     * 内部解表示
     */
    private static class Solution {
        private final PlanningProblem problem;
        private final List<ActivityVar> scheduled = new ArrayList<>();
        private final List<ActivityVar> unscheduled = new ArrayList<>();
        /** activityId -> 原始时间窗快照（求解过程中 earliestMin/latestMin 会被复写为排定时刻） */
        private final Map<String, TimeWindow> baseWindows;

        public Solution(PlanningProblem problem) {
            this.problem = problem;
            this.baseWindows = new HashMap<>();
            if (problem != null && problem.getActivities() != null) {
                for (ActivityVar a : problem.getActivities()) {
                    if (a.getId() != null) {
                        baseWindows.put(a.getId(), new TimeWindow(a.getEarliestMin(), a.getLatestMin()));
                    }
                }
            }
        }

        /** 取活动的原始时间窗；未登记（如外部临时构造的活动）时退回其当前值 */
        public TimeWindow baseWindow(ActivityVar act) {
            TimeWindow w = (act.getId() == null) ? null : baseWindows.get(act.getId());
            return w != null ? w : new TimeWindow(act.getEarliestMin(), act.getLatestMin());
        }

        public void addScheduled(ActivityVar act) {
            scheduled.add(act);
        }

        public void insertScheduled(int pos, ActivityVar act) {
            scheduled.add(pos, act);
        }

        public void addUnscheduled(ActivityVar act) {
            unscheduled.add(act);
        }

        public void removeUnscheduled(ActivityVar act) {
            unscheduled.removeIf(a -> a.getId().equals(act.getId()));
        }

        public void setScheduled(List<ActivityVar> acts) {
            scheduled.clear();
            scheduled.addAll(acts);
        }

        public List<ActivityVar> getScheduled() {
            return new ArrayList<>(scheduled);
        }

        public List<ActivityVar> getUnscheduled() {
            return new ArrayList<>(unscheduled);
        }

        public double getObjective() {
            double obj = 0;
            for (ActivityVar act : scheduled) {
                obj += act.getPriorityWeight();
            }
            return obj;
        }

        public Solution copy() {
            Solution copy = new Solution(problem);
            for (ActivityVar a : this.scheduled) {
                copy.scheduled.add(a.toBuilder().build());
            }
            copy.unscheduled.addAll(this.unscheduled);
            return copy;
        }
    }
}