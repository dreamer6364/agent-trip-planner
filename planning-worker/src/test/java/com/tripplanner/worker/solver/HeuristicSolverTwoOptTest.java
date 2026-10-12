package com.tripplanner.worker.solver;

import com.tripplanner.worker.dto.SolverResult;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.PlanningProblem;
import com.tripplanner.worker.solver.model.TravelMatrix;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-033：HeuristicSolver 2-opt 操作的是副本，优化结果全部丢失且时间被污染。
 *
 * <p>原实现的三个症状各自对应下面一个用例：
 * <ol>
 *   <li>反转的是 {@code getScheduled()} 的防御性拷贝且从不写回 → 顺序改进 100% 丢失；</li>
 *   <li>{@code recomputeSchedule} 直接 {@code set} 共享对象 → 按试算顺序算出的时刻
 *       被贴回原顺序的活动，行程时间自相矛盾；</li>
 *   <li>模拟退火只按温度曲线收敛，与 {@code SolverConfig.maxTimeSeconds} 脱节。</li>
 * </ol>
 */
class HeuristicSolverTwoOptTest {

    private static final int DAY_END = 1440;

    // ===== 用例 1~3：小规模确定性场景，几何上存在一个可被 2-opt 解开的交叉 =====

    /**
     * 距离（分钟）矩阵：贪心构造会得到 0→1→2→3→4 的顺序（总在途 305 分钟），
     * 而反转 [1..2] 之后是 0→2→1→3→4（125 分钟），是 2-opt 必须抓到的改进。
     */
    private static final int[][] CROSS_DISTANCES = {
            {0, 100, 10, 100, 5},
            {100, 0, 100, 10, 100},
            {10, 100, 0, 100, 100},
            {100, 10, 100, 0, 5},
            {5, 100, 100, 5, 0}
    };

    @Test
    @DisplayName("2-opt 的顺序改进必须真的写回解：总在途时间下降")
    void twoOptImprovementIsPersisted() {
        List<ActivityVar> acts = crossActivities();
        TravelMatrix tm = matrix(CROSS_DISTANCES);
        PlanningProblem problem = problem(acts, tm, 30);

        SolverResult result = new HeuristicSolver().solve(problem);

        assertThat(result.isSuccess()).isTrue();
        List<ActivityVar> out = result.getScheduled();
        assertThat(out).hasSize(acts.size());

        int greedyOrderTravel = travelOf(acts, tm);          // 0→1→2→3→4 = 305
        assertThat(travelOf(out, tm))
                .as("修复前 tryTwoOpt 只反转副本、从不 setScheduled，顺序改进全部丢失，总在途仍是 %s",
                        greedyOrderTravel)
                .isLessThan(greedyOrderTravel);
    }

    @Test
    @DisplayName("排定时刻必须与输出顺序自洽：按输出顺序严格递增且 结束=开始+时长")
    void scheduledTimesAreConsistentWithOutputOrder() {
        List<ActivityVar> acts = crossActivities();
        TravelMatrix tm = matrix(CROSS_DISTANCES);
        PlanningProblem problem = problem(acts, tm, 30);

        List<ActivityVar> out = new HeuristicSolver().solve(problem).getScheduled();

        assertThat(out).hasSize(acts.size());
        for (int k = 0; k < out.size(); k++) {
            ActivityVar act = out.get(k);
            assertThat(act.getLatestMin())
                    .as("活动 %s 的结束时刻应等于 开始 + 时长", act.getId())
                    .isEqualTo(act.getEarliestMin() + act.getPreferredDurationMin());
            if (k > 0) {
                assertThat(act.getEarliestMin())
                        .as("输出顺序里第 %d 个活动的开始时刻必须晚于第 %d 个 —— "
                                + "修复前 recomputeSchedule 把「反转顺序」的时刻写回共享对象，"
                                + "而 solution 的顺序没变，于是时间点在行程里前后倒流", k, k - 1)
                        .isGreaterThan(out.get(k - 1).getEarliestMin());
            }
        }
    }

    @Test
    @DisplayName("试算不得污染 problem 里的原始活动对象（transit 是按引用加入 scheduled 的）")
    void trialMustNotMutateOriginalActivities() {
        List<ActivityVar> acts = crossActivities();
        TravelMatrix tm = matrix(CROSS_DISTANCES);
        PlanningProblem problem = problem(acts, tm, 30);

        new HeuristicSolver().solve(problem);

        // transit 走的是 solution.addScheduled(act) 分支，直接就是 problem 里那个对象。
        // 修复前 recomputeSchedule 会 set 它的 earliestMin/latestMin；
        // 修复后重算返回新对象，入参一个字段都不动。
        for (ActivityVar act : acts) {
            assertThat(act.getEarliestMin()).as("活动 %s 的原始最早开始被改写", act.getId()).isEqualTo(0);
            assertThat(act.getLatestMin()).as("活动 %s 的原始最晚结束被改写", act.getId()).isEqualTo(DAY_END);
        }
    }

    // ===== 用例 4：模拟退火的 wall-clock 预算 =====

    @Test
    @DisplayName("模拟退火必须在 maxTimeSeconds 预算内结束，而不是等温度降到 0.1")
    void simulatedAnnealingRespectsTimeBudget() {
        int n = 80;
        int[][] line = new int[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                line[i][j] = Math.abs(i - j) * 5;
            }
        }
        List<ActivityVar> acts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            acts.add(visit(i, "b" + i, 45, 8000));
        }
        // 预算给 1 秒：温度从 100 降到 0.1 需要约 1378 档 × 10 次邻域试算，
        // 远不止 1 秒 —— 没有 wall-clock 上限时这个配置形同虚设。
        PlanningProblem problem = problem(acts, matrix(line), 1);

        long t0 = System.currentTimeMillis();
        SolverResult result = new HeuristicSolver().solve(problem);
        long elapsed = System.currentTimeMillis() - t0;

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getStats())
                .as("求解实际耗时 %d ms，远超 1s 预算 —— 模拟退火没有 wall-clock 上限", elapsed)
                .containsEntry("timeBudgetExceeded", true);
        // 1s 预算 + 一次邻域试算的溢出，实测量级 ~1s；
        // 没有 wall-clock 上限时同一份输入要跑 ~7s（温度 100→0.1 需 1378 档 × 10 次试算）。
        assertThat(elapsed).isLessThan(4_000L);
    }

    // ===== 辅助 =====

    private List<ActivityVar> crossActivities() {
        List<ActivityVar> acts = new ArrayList<>();
        acts.add(visit(0, "a0", 60, DAY_END));
        acts.add(visit(1, "a1", 60, DAY_END));
        acts.add(visit(2, "a2", 60, DAY_END));
        acts.add(visit(3, "a3", 60, DAY_END));
        acts.add(transit(4, "t4", 30, DAY_END));
        return acts;
    }

    private static ActivityVar visit(int seq, String id, int duration, int latestEnd) {
        return ActivityVar.builder()
                .id(id)
                .seq(seq)
                .name("P" + seq)
                .type("visit")
                .priority("must")
                .priorityWeight(10)
                .minDurationMin(duration)
                .preferredDurationMin(duration)
                .maxDurationMin(duration)
                .earliestMin(0)
                .latestMin(latestEnd)
                .transportMode("walk")
                .build();
    }

    private static ActivityVar transit(int seq, String id, int duration, int latestEnd) {
        return ActivityVar.builder()
                .id(id)
                .seq(seq)
                .name("T" + seq)
                .type("transit")
                .priority("must")
                .priorityWeight(0)
                .minDurationMin(duration)
                .preferredDurationMin(duration)
                .maxDurationMin(duration)
                .earliestMin(0)
                .latestMin(latestEnd)
                .transportMode("walk")
                .isTransit(true)
                .build();
    }

    /** 直接把传入的整数矩阵当作「分钟」使用，避免走直线距离换算导致数值不确定 */
    private static TravelMatrix matrix(int[][] minutes) {
        int n = minutes.length;
        int[][][] times = new int[n][n][1];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                times[i][j][0] = minutes[i][j];
            }
        }
        return TravelMatrix.builder()
                .size(n)
                .travelTimeMinutes(times)
                .distanceMeters(minutes)
                .modeIndex(Map.of("walk", 0))
                .build();
    }

    private static PlanningProblem problem(List<ActivityVar> acts, TravelMatrix tm, int maxTimeSeconds) {
        return PlanningProblem.builder()
                .tripId("trip-1")
                .versionId("ver-1")
                .taskId("task-1")
                .activities(acts)
                .travelMatrix(tm)
                .solverConfig(PlanningProblem.SolverConfig.builder()
                        .maxTimeSeconds(maxTimeSeconds)
                        .build())
                .build();
    }

    private static int travelOf(List<ActivityVar> seq, TravelMatrix tm) {
        int total = 0;
        for (int k = 1; k < seq.size(); k++) {
            total += tm.getTravelTime(seq.get(k - 1).getSeq(), seq.get(k).getSeq(),
                    seq.get(k).getTransportMode());
        }
        return total;
    }
}
