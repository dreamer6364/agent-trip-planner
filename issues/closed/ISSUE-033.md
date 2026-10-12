# ISSUE-033 · HeuristicSolver 2-opt 操作的是副本，优化结果全部丢失且时间被污染

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-033 |
| 优先级 | **P1** |
| 模块 | planning-worker |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复 1.38.33） |
| 修复人 | 开发 |
| 修复日期 | 2026-10-12 |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |

## 位置

planning-worker/.../solver/HeuristicSolver.java:191-208、230、324、417-419、162、256-288；planning-worker/.../model/PlanningProblem.java:81

## 问题描述

tryTwoOpt 里 seq = solution.getScheduled() 返回防御性拷贝（new ArrayList<>(scheduled)），反转的是副本，且全程未调用 solution.setScheduled(...)（对比 tryRelocate:230 有调用）。由于是浅拷贝，recomputeSchedule 的 act.setEarliestMin(start) 会按反转后的顺序修改共享对象的时间字段。另：模拟退火无 wall-clock 上限，与 SolverConfig.maxTimeSeconds=30 配置脱节。

## 代码证据

```
HeuristicSolver.java:192,200,202
  List<ActivityVar> seq = solution.getScheduled();     // 副本
  Collections.reverse(seq.subList(i+1, j+1));          // 改副本
  recomputeSchedule(seq, tm);                          // 按新顺序写回共享对象时间
  return true;                                         // 恒 true，未 setScheduled
HeuristicSolver.java:417-419  return new ArrayList<>(scheduled);
```

## 影响

1) 2-opt 的顺序改进 100% 丢失，路径优化失效；2) 按错误顺序重算的时间被写回原顺序的活动 → 行程时间自相矛盾；
3) localSearch 因 tryTwoOpt 恒返回 true 而反复 continue，空转至 MAX_ITERATIONS=1000。

## 复现 / 触发条件

对已规划行程执行重新规划，对比优化前后的路径总时长（应无改善且时间可能错乱）

## 修复建议

1) tryTwoOpt 修改后调用 solution.setScheduled(seq)；
2) 或改为先深拷贝活动对象再重算时间，避免污染原 solution；
3) 返回值改为真实的改善判断；
4) 模拟退火增加 wall-clock 时间上限，与 maxTimeSeconds 对齐。

---

## 修复记录（1.38.33）

### 实际改动

`planning-worker/src/main/java/com/tripplanner/worker/solver/HeuristicSolver.java`（+157 / -49）
新增 `HeuristicSolverTwoOptTest`（4 例）。commit 见 `docs/CHANGELOG.md` 1.38.33。

1. **`tryTwoOpt` 写回解**：遍历所有 (i, j) 区段，挑**总在途时间下降最多**的那个，
   确认严格更优后 `solution.setScheduled(bestSeq)`；不再"第一个可行就返回 true"。
   新增 `totalTravel(seq, tm)` —— 目标函数 `getObjective()` 只累加优先级权重、与顺序无关，
   不能用来判断换序是否更优。
2. **`recomputeSchedule` 改为纯函数**：返回**新对象**列表（`toBuilder()`），
   入参一个字段都不动；某个活动超出时间窗时返回 `null` 表示"该顺序不可行"。
   原来的 `isFeasibleAfterSwap` / `recomputeAndCheck` 随之删除（判定已并入重算）。
3. **时间窗取原始快照**：新增 `record TimeWindow` 与 `Solution.baseWindow(act)`，
   在 `Solution` 构造时把 `problem.getActivities()` 的 `(earliestMin, latestMin)`
   快照进 `baseWindows`。求解中这两个字段会被复写为"开始 / 结束"，
   原实现拿被写窄的值当窗口重算 —— 这是 2-opt 即使写回也推不动的**第二层原因**。
4. **`tryRelocate` 同步收紧**：只在总在途时间严格下降时接受，且插入后整段重算再写回；
   试插入失败/不优就 `tempSeq.remove(pos)` 回滚。`tryInsertAt` 改用原始窗口
   （原来用被写窄的 `latestMin`，活动只能原地不动，relocate 永远找不到改进）。
5. **时间预算**：`solve()` 计算 `deadline = startTime + maxTimeSeconds * 1000`
   （配置缺失或 <= 0 回退 30s），局部搜索与模拟退火共用；模拟退火的降温循环
   加 wall-clock 判据并用标签 `outer:` 跳出。stats 新增 `timeBudgetExceeded`。

### 复现与验证

新增 `HeuristicSolverTwoOptTest`（planning-worker 首次覆盖求解器）。
构造一个几何上存在交叉的小规模问题：5 个活动（4 个 visit + 1 个 transit），
贪心构造得到 0→1→2→3→4，总在途 **305 分钟**；反转 [1..2] 后为 0→2→1→3→4，
总在途 **125 分钟** —— 这是 2-opt 必须抓到的改进。

| 用例 | 断言 | 修复前实测 |
|---|---|---|
| `twoOptImprovementIsPersisted` | 输出总在途 < 305 | **恒等于 305**（改进丢失） |
| `scheduledTimesAreConsistentWithOutputOrder` | 输出序列开始时刻严格递增，且 `latestMin == earliestMin + 时长` | **失败**：`expected: 30 but was: 1440` —— transit 仍是未排定的原始窗口，且时间点在行程中前后倒流 |
| `trialMustNotMutateOriginalActivities` | 求解后 `problem.getActivities()` 原始时间窗不变 | 通过（该场景下 2-opt 因第 3 条原因根本没触发）；一旦 `recomputeSchedule` 恢复成原地 `set` 即变红 |
| `simulatedAnnealingRespectsTimeBudget` | `maxTimeSeconds=1`、80 个活动 → `timeBudgetExceeded == true` 且耗时 < 4s | **失败**：耗时 **6892 ms**，且无该统计项 |

**反向验证**：主代码 `git show HEAD:...` 还原后 `Tests run: 4, Failures: 3`，
恢复修复版本后 4/4 通过。

全仓回归：common 94 / auth 94 / trip 153 / plan 124 / **worker 77** / notification 83 /
gateway 74，`BUILD SUCCESS`。

### 一个值得记下的发现

修复前 2-opt 之所以看起来"只是不生效"而不是"排错乱"，是因为 `recomputeAndCheck`
用的是**已被排定的** `earliestMin`（不是原始窗口）当下界：反转会把时间推到远晚于
原排定结束时刻，`end > act.getLatestMin()` 几乎必然成立 —— 于是 `isFeasibleAfterSwap`
恒为 false，`tryTwoOpt` 连"污染时间"这一步都走不到，直接返回 false。
也就是说这条路径上是**两个错误互相掩盖**：只修"不写回"的话，2-opt 依然一次都不会触发。

---

## 遗留

1. **模拟退火的接受准则仍是失效的**：`delta = 邻居目标 − 当前目标`，而目标函数只累加
   优先级权重、与顺序无关 → 换序邻域 `delta` 恒为 0，`Math.exp(0/T) == 1`，
   **任何邻域解都会被接受**，退火退化成随机游走；只有 `tryInsertUnscheduled`
   （增加已排活动数）能真正抬高目标值。本轮按 issue 范围只补了时间预算。
   若要让退火真正有意义，目标函数应改为"优先级权重 − 在途时间成本"。
2. **2-opt 允许反转包含 transit / buffer 的区段**，语义上可以把交通段挪到行程开头。
   属既有行为（`tryRelocate` 只跳过了"以 transit 为移动对象"），本轮未改动。
3. `tryRelocate` 重排后不重算下游时刻的问题已在本轮一并处理（整段重算后写回）。

## 回归测试

- `planning-worker/src/test/java/com/tripplanner/worker/solver/HeuristicSolverTwoOptTest.java`
