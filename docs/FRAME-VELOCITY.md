# 移动门的速度继承（frame velocity）

状态：**已实现**（2026-12-01 同步）。采样链（按需范围 + 10 tick 回扫 + 两侧各持一份 tracker）
已接线；**传送路径已改为相对语义 `d' = R·d`，不再加减参考系速度**。

- 本文描述的是**代码里现在的行为**，不是设计方案。
- 本次同步只改文档，**没有运行构建、没有重跑测试**；文中提到的测试名是既有的、用于定位行为约定的用例。
- 相关：[VELOCITY.md](VELOCITY.md)（采样时机、差分缺陷的数值推导、直供 API 的反编译证据）、
  [SABLE-INTEGRATION.md](SABLE-INTEGRATION.md)（姿态接入本身）。
- 证据标记沿用 VELOCITY.md：【代码】= 直接读本仓库源码核对；【仓库注释】= 只来自本仓库代码注释
  （它引用了某次反编译，本次**没有重跑 javap 复核**）；【推断】= 由前两者推出、未实测。

---

## 1. 问题定义：门跟着船动时，过门为什么必须继承速度

传送的本质是**在两个参考系之间搬运一个物体**。位置搬对了只保证"落在门里"，速度搬错了表现为物理不连续。

> **2026-12-01 同步：结论变了。** 本节（1.1/1.2）论证的"必须扣源侧、必须加目标侧"是**旧实现**
> （`PortalTransform#mapVelocity`）的设计动机。现行传送改用**相对语义** `d' = R·d`
> （`PortalTransform#mapRelativeVelocity`），**一项参考系速度都不出现**——因为
> `Entity#getDeltaMovement()` 在 Sable 载具上**不含船速**，那个"扣"扣掉的是不存在的量。
> 推导与两种失败形态见 [VELOCITY.md](VELOCITY.md) 1.6 节。本节保留，是因为它仍然解释了
> **为什么不能只做一半**——只是现在"做对"的答案变成了"两半都不做"。
> 下面的表格请当作"旧公式的行为"来读，不是现状。

`PortalTransform#mapVelocity` 的语义是"先扣源侧、旋转、再加目标侧"，两侧传 `FrameVelocity.ZERO`
时它退化成纯旋转（模长不变、方向按门基底旋转）。静止门下这是对的；门挂在移动的子层级（船）上就出问题。

### 1.1 症状 A：目标门在动 → 人被门甩下

船速 0.5 格/tick（= 10 格/秒），玩家站在静止世界里的 A 门前面（世界速度为 0），穿过 A 门到 B 门（B 门装在这条船上）。

| 量 | 不继承速度 | 继承速度 |
| --- | --- | --- |
| 出射世界速度 | `R·(0 − 0) + 0 = 0` | `R·(0 − 0) + v_船 = 0.5` 格/tick |
| 一 tick 后玩家与甲板的相对位置 | 甲板前进 0.5 格，玩家原地 → 相对后退 0.5 格 | 相对静止 |
| 观感 | 玩家"被门甩下"，站在原地看着船开走 | 玩家落在甲板上跟着走 |

这就是"穿门后相对目标船本应静止，世界速度却丢掉了"的那一半：丢掉的是**目标侧**的参考系速度。

### 1.2 症状 B：源门在动 → 人带着世界速度飞出

反过来，玩家站在船上（世界速度 = 0.5 格/tick）穿过船上的门，落到静止世界的门。

- 不扣源侧速度：出射速度 `R·0.5` ≈ 0.5 格/tick，玩家以"被弹射"的姿态冲出去。
- 扣掉源侧速度：出射 `R·(0.5 − 0.5) + 0 = 0`，玩家落在门口站着。

"扣源侧"与"加目标侧"不是可选项的两个分支，而是**同一次映射的两半**。
只做一半比不做更糟：只扣不加 → 相对目标船后退；只加不扣 → 速度翻倍。
这就是旧实现（`mapVelocity`）接线时两侧都传真实速度、而不是只传一侧的原因。

> **但这两半现在都不做了**，因为"传真实速度"这个前提在 Sable 载具上不成立：
> `getDeltaMovement()` 不含船速，把它当世界速度去"扣源侧"，扣的是不存在的量。
> 现行语义是 `d' = R·d`（3.3 节）。1.1 / 1.2 的症状描述仍然准确——
> **症状没有变，变的是根因与修法**：现在的"被甩下"是缺挂载（第 6 节第 3 条），
> 不是速度没继承。

### 1.3 角速度：为什么不能只搬线速度

门离旋转中心越远，切向速度越大。取 ω = 0.02 rad/tick、门在距中心 r = 10 格处：

```
|v_切| = |ω × r| = 0.02 × 10 = 0.2 格/tick（= 4 格/秒）
```

只继承线速度（甚至只继承"中心点的速度"）时，这 0.2 格/tick 完全丢失，玩家过门后立刻相对甲板横向滑走。
更糟的是**落点选择**：`FrameVelocity.at(p)` 的取值随 p 变化，所以必须在**实体实际位置**上求速度场
（`mapVelocity` 的 `p` 就是实体当前坐标），而不是在门原点或船中心求一个标量速度再套给所有实体。

### 1.4 不继承的次生影响

- `changeDimension` 的 `DimensionTransition` 里带的初速度是实体进入目标维度的唯一初值；
  传 0 等于让玩家以"自由落体"进入目标维度，若目标门开在船甲板上方，玩家会先掉下去再被甲板接住。
  **（2026-12-01 同步）** 相对语义下"传 0"恰恰是**正确**结果（相对甲板静止 ⇒ `d' = R·0 = 0`），
  这条次生影响因此不再成立：跨维度初速度为 0 时，玩家会"相对目标门静止"进入，
  而不是"带着世界速度自由落体"。
- 高速船（> 0.5 格/tick）下，速度误差在一 tick 内就超过一格，跨维度时的区块票据（`TicketType.PORTAL`）
  以落点为中心，落点偏差会连带影响加载范围。

---

## 2. 数据来源：为什么是差分

> **2026-12-01 同步：本节的立论前提已被推翻。** 原文说"Sable 的 `SubLevelAccess` 只提供姿态、
> 不提供速度，所以唯一可行的来源是姿态差分"——这不成立：companion 1.6.0 有
> `SableCompanion#getVelocity(Level, SubLevelAccess, Vector3dc, Vector3d)`（点速度，每秒），
> 现已作为**直供主路径**接进 `SableCompat#velocityAt` / `#velocityOfSubLevel`，
> 差分退居**兜底**（Sable 不在场 / 索引 miss / 直供抛异常）。
> 反编译证据与两个坑（单位每秒、`pos` 是子层级局部坐标）见 [VELOCITY.md](VELOCITY.md) 第 3 节。
> 本节保留的是差分**仍然有效**的数学与理由——它现在是兜底路径的规范。
> 而且传送本身已经不用这两条中的任何一条（见 3.2/3.3）。

`Pose` 只有 `position` + `rotation`，**没有速度**；差分因此仍是"拿不到直供时"的唯一手段。

### 2.1 差分的定义

```
linear  = (p₂ − p₁) / dt
angular = axis(Δq) · angle(Δq) / dt,   Δq = q₂ ⊗ q₁⁻¹
center  = p₂
```

### 2.2 采样时机：服务端 tick，不用渲染帧

| 采样位置 | 频率 | 优点 | 代价 |
| --- | --- | --- | --- |
| 服务端 tick（`ServerTickEvent.Post`） | 20 Hz | 与实体运动、与穿越判定同一个 tick；无渲染竞态 | 差分是 tick 平均值，物理子步的高频成分被抹掉；dt 只能是整数 tick |
| 客户端渲染帧 | 60–240 Hz | 频率高、能贴近物理子步 | 姿态通常已按 partialTick 插值 → 差分得到"插值速度"，在插值端点附近失真；渲染线程与服务端 tick 线程共享写入 → 读到半更新值；帧率参与物理量计算 |

**传送判定只用服务端 tick 采样。** 理由不是"哪个更准"，而是**可重复性**：帧率会随整合包、分辨率、
机器负载变化，若帧差分进了传送逻辑，同一个存档在不同机器上过门速度不同，这种 bug 无法用 GameTest 复现。

混用两者的具体后果：

- **dt 单位错配**：把"帧差 3 帧"当成"3 tick"除以 20 Hz 的位移，速度差 20/60 ≈ 1/3 倍。
- **采样时刻与判定时刻不同 tick**：`handleSide` 用上一 tick 与本 tick 的世界位置判定穿越，
  若速度来自更早的样本，"落点速度"对应的是穿越之前的船速，加速中的船会明显偏移。
- **乱序采样**：渲染帧把更旧的 tick 写回同一个 tracker，下一次服务端采样算出 `dt <= 0`。
  本实现对它的约定是**返回 ZERO 且不覆盖基准样本**（见 4.2），于是表现为"这一次没继承速度"，
  而不是服务端崩溃或速度变成天文数字。
  **（2026-12-01 同步）** 这条在现行实现里已不可能跨侧发生：两侧各持一份 tracker，
  渲染帧写的是 `CLIENT`、服务端 tick 写的是 `SERVER`。约定本身（`dt <= 0` → ZERO 且不覆盖基准）
  仍然有效，仍由 `PoseDiffVelocityTrackerTest` 钉住。

> **现状注记（2026-12-01 同步：原结论已过期，这里已改写）**
>
> 【代码】采样发生在 `SableCompat#refresh` 里，调用点仍是两处：服务端
> `AeroPortals#onServerTick` 与客户端渲染帧 `PortalRenderHook#onRenderLevel`。
> 但**两侧不再共用同一个 tracker**：`SableCompat` 有 `CLIENT` / `SERVER` 两份
> `Side` record，每份各持 `InterestRanges` + `SubLevelRefreshPolicy` +
> `PoseDiffVelocityTracker`。去重键因此是"侧 + tick"：服务端传 `getTickCount()`、
> 客户端传 `level.getGameTime()`，两个计数器各记各的 `lastDecidedTick`，
> 不会互相把对方的采样判成"同 tick 已决策"。
>
> 依据：`SableCompat.java` 的 `Side` record 与 `CLIENT`/`SERVER` 两个静态常量、
> `sideOf(Level)`；`SubLevelRefreshPolicy` 的 `lastDecidedTick` 是**实例字段**（每侧一份）。
> 这一条原来写的"已知风险，尚未修复"已经作废，6.5 节同步改写。

### 2.3 dt 必须用单调计数器，不要用 `level.getGameTime()`

不同维度 / 不同 `ServerLevel` 的 gameTime 起点不同，跨维度时差值可能变成负数
（→ 返回 ZERO，静默丢速度）或巨大值（→ 速度被除成接近 0）。

正确做法是一个单调递增的 tick 计数。当前接线里：

- 服务端传 `MinecraftServer#getTickCount()`——全服唯一、单调递增，符合要求；
- 客户端传 `level.getGameTime()`，它只用于**按 tick 去重**（`SubLevelRefreshPolicy#lastDecidedTick`，
  每侧一个实例），不参与传送速度。原文提到的 `refreshedAt` 字段已经随按需刷新重构消失。

`PoseDiffVelocityTracker` 本身不假设任何 tick 率：`dt` 就是传入计数器的差，
返回的线速度是"每 tick 格"、角速度是"每 tick 弧度"。类里不做单位换算，也不假设 20 TPS——
一旦假设了，改 tick 率的整合包就会静默错 2 倍。

### 2.4 旋转差必须用四元数相对旋转，不能分量相减

```java
// 错：分量相减
double wx = q2.x - q1.x; // ...

// 对：世界系相对旋转 Δq = q₂ ⊗ q₁⁻¹，再取轴角
Quaterniond delta = new Quaterniond(q2).mul(new Quaterniond(q1).conjugate());
```

三个具体理由：

1. **q 与 −q 是同一个姿态**。分量相减时，一次符号翻转会让"没动"变成差出 `2q` 的假旋转，
   角速度瞬间爆表（`2·acos(w)` 逼近 2π）。
2. **非线性**。分量差不正比于角速度：绕单轴旋转 θ 时 `sin(θ/2)` 才是分量，θ 大时误差不可忽略；
   轴角必须由 `w` 反解，不能线性化。
3. **多轴与顺序**。`q₂ − q₁` 没有"旋转"的含义，两个不同轴的旋转相减得不到任何一个轴。

顺序也必须写对：`Δq = q₂ ⊗ q₁⁻¹` 是**世界系**下的相对旋转（本 mod 的 `Pose` 约定是"局部 → 世界"）；
`q₁⁻¹ ⊗ q₂` 得到的是**体坐标系**下的同一个旋转，两者轴向不同，混用会让角速度指向错误方向，
且这个错误只在门不在旋转中心时暴露（船体中心附近的测试会全部通过）。

反解轴角：

```
θ    = 2·acos(clamp(w, −1, 1))       // 先把 Δq 归一化
axis = (x, y, z) / sin(θ/2)
ω    = axis · θ / dt
```

若 `w < 0`，先取 `−Δq`（同一个姿态、相反的符号），得到 θ ∈ [0, π] 的最短弧——
否则一条 179° 的旋转会被解释成 181°，方向相反。`sin(θ/2) ≈ 0` 时（θ≈0）角速度按 0 处理，
不拿浮点噪声当轴。

---

## 3. 已实现的行为：接线在哪里

### 3.1 采样：按需范围 + 10 tick 周期回扫，**不是每 tick 全量**

> **2026-12-01 同步：原文"每 tick 枚举一次子层级"已过期。** 现在 `refresh` 每 tick 最多做一次
> **决策**，而且经常一次 Sable 调用都不做。

【代码】`SableCompat#refresh(level, tick)` 的实际流程：

1. 先问"这一侧有没有待消费的声明范围"（`side.ranges().pendingCount() > 0`），
   **再**交给 `SubLevelRefreshPolicy#decide`——顺序不能反，先 drain 再决策会在"这一 tick
   已经刷新过"时把调用方的声明丢掉，下一 tick 退化成全量回扫。
2. `decide` 的优先级（`SubLevelRefreshPolicy#decide`）：

   | 顺序 | 条件 | 结果 |
   | --- | --- | --- |
   | 1 | `tick == lastDecidedTick`（同 tick 重复调用） | `NONE`，计数 `skipped` |
   | 2 | 有 miss 待处理且距上次全量 ≥ `DEFAULT_FORCED_SCAN_INTERVAL_TICKS`（20 tick） | `FULL` |
   | 3 | 调用方声明了范围 | `RANGED`（只枚举声明的盒子） |
   | 4 | 索引为空（首帧 / 换维度 / Sable 刚就绪） | `FULL` |
   | 5 | 距上次全量 ≥ `DEFAULT_FULL_SCAN_INTERVAL_TICKS`（10 tick） | `FULL` |
   | 6 | 其余 | `NONE` |

3. `RANGED` 时对每个声明盒调一次 `scan`（每个盒子 = 一次 `getAllIntersecting` 的 O(N) 惰性过滤）；
   `FULL` 时用 ±3e7 的全世界盒扫一遍，**并额外调 `indexTrackedShips`**——
   用 `getTrackingOrVehicleSubLevel(player)` 把"玩家所在的船"O(1) 地直接并入索引，
   不依赖任何声明。
4. 每条枚举结果走 `index(...)`，那里才做姿态采样：

   ```java
   side.velocity().observe(id, toPose(access.logicalPose()), tick);
   ```

5. 最后 `evictStale()` 回收 `INDEX_TTL_GENERATIONS = 400` 代都没被枚举到的条目。

两个调用点（都没改）：

- `AeroPortals#onServerTick`（`ServerTickEvent.Post`）→ `refresh(overworld(), getTickCount())`；
- `PortalRenderHook#onRenderLevel` → 先 `declareInterestAround(level, 相机, 96)`，
  再 `refresh(level, level.getGameTime())`。

另外 `PortalTeleportService#handleSide` 每 tick 每条链接每侧声明一个以门为中心、半径 32 的盒子
（`declareInterestAround`），这是"门在 32 格内时 dt = 1"的来源。

姿态先经 `Pose.fromRotatedAbout` 换算成我们的 `Pose`（公式差异见 SABLE-INTEGRATION 2.2），
差分器只看到统一的 `Pose`，不需要知道 Sable 的存在。

**采样 ≠ 使用**：上述差分值自 `b771d60` 起不再进入传送（见 3.3 与第 6 节）。

### 3.2 读取：`frameVelocity` 已被删除，传送不再读取参考系速度

> **2026-12-01 同步：原文整段已过期。** `PortalTeleportService#frameVelocity(FrameSpace)`
> **在 `b771d60` 里被删掉了**；`teleport(...)` 的签名也从
> `(level, entity, src, dst, dim, srcFrame, dstFrame)` 缩回 `(level, entity, src, dst, dim)`。
> 现在 `grep frameVelocity src/main` 只命中 `SableCompat` 里一句**已经过时的注释**
> （"当前唯一的消费者 PortalTeleportService#frameVelocity(FrameSpace)"）——生产代码里没有这个符号了。
> 那句注释本身也该改，但它属于 `.java`，本次同步按约束不动源码。

现在的读取点只有一个，而且读的不是速度场：

```java
Vec3 delta = entity.getDeltaMovement();                 // 「相对载具」的速度
Vector3d newVel = PortalTransform.mapRelativeVelocity(   // d' = R·d
        src, dst, new Vector3d(delta.x, delta.y, delta.z));
```

`SableCompat#velocityOfSubLevel` / `#velocityAt` 仍然存在、仍然可用（直供优先、差分兜底，
失败一律 `orElse(FrameVelocity.ZERO)`），但**当前没有生产调用方**——只被
`SableVelocityUnitsTest`、`SableCompatTest` 与 F3 叠加层的 `direct/fallback` 计数使用。
"取不到的语义是零速度、不是失败"这条契约**没有变**，只是暂时没有消费者。

### 3.3 映射：传送用 `mapRelativeVelocity`，不是 `mapVelocity`

【代码】传送路径（`PortalTeleportService#teleport`）调用的是：

```java
public static Vector3d mapRelativeVelocity(PortalGeometry src, PortalGeometry dst, Vector3d relative) {
    return rotateDirection(src, dst, relative);      // 只有一次旋转，没有任何参考系速度项
}
```

为什么参考系速度整项消失（`PortalTransform` 的 javadoc 推导）：

```
世界速度        w  = d + v_s                （载具把实体抬着走）
过门后应有      w' = R·(w − v_s) + v_d
deltaMovement   d' = w' − v_d = R·d
```

关键前提是 **`getDeltaMovement()` 不含船速**——Sable 靠每 tick 改写实体位置携带实体，
位移在插值层被抹平。【仓库注释】`EntitySubLevelUtil#setOldPosNoMovement` 把
`xOld/xo/yOld/yo/zOld/zo` 全设成同一位置值；本次**没有重跑 javap 复核**。
旧公式 `R·(d − v_s) + v_d` 因此扣掉了一个不存在的量：目标门静止时人被**反向射出**约一倍船速，
同基底几何下 `deltaMovement` 被弹成 2 倍船速、世界速度 3 倍
（`PortalRelativeVelocityTest` 的 `legacy*` 五条逐条钉住）。

**已知取舍（知情选择，不是 bug）**：这个语义保证**相对参考系的轨迹连续**，
不保证**世界动量连续**。两侧同船且 `d = 0` → 输出 0，人稳稳站在甲板上；
目标侧静止且 `d = 0` → 输出 0，人**不会**带着船速飞出去。
若要"船上的人穿过静止门后被以船速抛出"，公式得改成 `R·(d + v_s) − v_d`，
那样"同船静止"就不再是 0。两者不可兼得。

旧入口 `PortalTransform#mapVelocity(src, dst, p, v, srcFrame, dstFrame)` **仍然保留**，
函数体仍是"扣源侧 → 旋转 → 加目标侧"：

```java
Vector3d relative = new Vector3d(v).sub(srcFrame.at(p));
Vector3d mapped   = rotateDirection(src, dst, relative);
return mapped.add(dstFrame.at(mapPosition(src, dst, p)));
```

它的入参契约是**世界系真实速度**（javadoc 原文："调用方必须传已经含参考系拖带的速度"）。
现在只剩 `PortalTransformTest`、`PortalRelativeVelocityTest`、`VelocitySemanticsGameTest` 调用它。
改它时仍要注意：目标侧的 `at(...)` 用**映射后**的位置（速度场是位置相关的），
用错位置会让远离旋转中心的门出现固定偏移。

### 3.4 为什么 `lastKnown` 要单独缓存

**这个理由仍然成立，但"调用方"变了。** 原文说的"传送服务在一个 tick 内可能查多次同一个参考系"
是 `frameVelocity` 还在时的情形；`b771d60` 之后传送不再查参考系速度，所以现在**没有任何热路径**
会在同一 tick 内重复查同一个 id。这条缓存对生产代码而言暂时是"备而不用"。

机制本身没变：样本已经被本次 `observe` 覆盖成当前姿态了，"用两个样本现算"只能得到 `dt = 0`。
所以 `PoseDiffVelocityTracker` 在算完之后把结果单独存一份（`lastVelocity`），
`lastKnown(id)` 直接读它。这既避免重算，也让"这个 tick 的速度"语义明确。

`lastVelocity` 跟着样本一起淘汰（`trim` 里 `retainAll`），否则被裁掉的参考系会留一条永不更新的速度。
`dt <= 0` 的分支**不写** `lastVelocity`，所以重复采样不会把有效速度冲成零
（`PoseDiffVelocityTrackerTest#lastKnownReturnsTheMostRecentComputedVelocity` 钉住这条）。

【代码】**`lastKnown` 不带时间戳**：调用方无法判断"这条速度是几 tick 前的"。
船 5 tick 没被采样时，返回的仍是 5 tick 前那次区间的平均值，看起来和"本 tick 的速度"一模一样。

---

## 4. `PoseDiffVelocityTracker` 的行为约定

纯类：只依赖 `Pose`、`FrameVelocity` 与 JOML，**不 import 任何 Minecraft 类型**，
因此可以在纯 JUnit 里用具体数值断言（`PoseDiffVelocityTrackerTest`）。

| # | 情形 | 返回 | 理由 |
| --- | --- | --- | --- |
| 4.1 | 首次 `observe`（该 id 无历史） | ZERO | 没有参照，任何猜测都是错的。代价：船刚被采样后的第一次过门不继承速度 |
| 4.2 | `dt == 0` 或 `dt < 0` | ZERO，**且不覆盖基准样本** | 重复/乱序采样不应污染基准；若把基准更新到更早的 tick，下一次会算出巨大 dt 并得到荒谬速度 |
| 4.3 | 姿态完全相同 | ZERO（线速度与角速度都是 0） | 静止是常态，必须精确为 0 而不是 1e-17 的噪声 |
| 4.4 | 纯旋转 | 线速度 0，角速度 = 轴 · θ / dt | 见 2.4；`w < 0` 取最短弧 |
| 4.5 | 纯平移 | 角速度 0，线速度 = Δp / dt，`center = p₂` | 于是 `at(p₂) == linear` 恒成立 |
| 4.6 | `id == null` 或 `pose == null` | ZERO | 调用方可能从损坏存档/payload 拿到 null；不在热路径上抛 NPE |
| 4.7 | 非有限四元数/位置（NaN/Inf） | ZERO | 宁可这一 tick 不继承速度，也不要把 NaN 写进 `setDeltaMovement`（那会让实体位置变成 NaN，且很难从日志看出源头） |
| 4.8 | 单位 | **由调用方保证一致**：返回"每 tick 格 / 每 tick 弧度" | 见 2.3 |
| 4.9 | 线程 | 单线程使用（无锁） | 见 6.5：风险已消除，因为两侧各持一份实例 |

关于 4.8 再补一句：`FrameVelocity` 本身不带单位，`mapVelocity` 只做加减与旋转，
所以"格/tick"还是"格/秒"不影响映射的正确性，只影响**与 `entity.getDeltaMovement()` 对接的那一步**——
而原版的 `deltaMovement` 就是"每 tick 格"，所以用 tick 为单位最省事，不需要乘 20。

【代码】Sable 直供值走的是"每秒"，所以必须先换算：`frame/SableVelocityUnits#perSecondToPerTick`
（`× 0.05`，`TICKS_PER_SECOND = 20.0` 写死，与 Sable 物理步长 `0.05` 同源）。
漏了这一步的船速会大 20 倍，而**静止的船看起来完全正常**——这是 `SableVelocityUnitsTest` 存在的唯一理由。
注意这条换算目前只在直供路径上生效，而直供没有生产调用方。

---

## 5. 实现要点

- 内部 `LinkedHashMap<UUID, Sample>`（`Sample = pose + tick`），每次 `observe` 先 `remove` 再 `put`，
  于是**迭代顺序即"最近采样顺序"**，`trim` 从头部淘汰 → LRU 语义，无需额外计数器。
- `center` 取**本次采样的 `position`**。这不是随手选的：`linear` 是 `p₂` 这一点的世界速度，
  而刚体速度场是 `v(p) = v(center) + ω × (p − center)`，所以以 `p₂` 为 `center` 时
  `FrameVelocity.at(p₂) == linear` 恰好成立（测试锁死）。换任何别的参考点（门原点、包围盒中心）
  都会让 `at()` 的角速度项多出一个常数偏移。
- 默认容量 256（每 tick 采样的 id 数量级是"几条船"）；上限存在的意义是防止存档里的陈旧 UUID 无界累积。
  `observe` 内部会自动裁剪，`prune` 只是显式控制（`prune(0)` 即清空）。
- 四元数归一化与 `sin(θ/2)` 都有下限保护（`1e-12`）：零四元数归一化会得到 NaN，
  θ≈0 时轴未定义，`(x,y,z)/sinHalf` 会把浮点噪声放大成任意轴。
- `forget(id)` 丢弃单个参考系的历史。**（2026-12-01 同步：原文"当前接线没有调用它"已过期）**
  【代码】`SableCompat#evictStale` 在淘汰索引条目时会**对两侧都调** `forget`：
  `CLIENT.velocity().forget(id)` + `SERVER.velocity().forget(id)`——同一条船可能被两侧都采样过，
  只清一侧会留下另一侧一条永不更新的速度。触发条件是
  `now - indexed.generation() > INDEX_TTL_GENERATIONS`（400 代）。
  容量淘汰（`trim` 里的 `retainAll`）仍然在，两条路径互补。

---

## 6. 未验证与风险

1. **真实 Sable 环境下的端到端未验证。** 从未在装有 Sable / Create Aeronautics 的环境里跑过
   "站在匀速船上过门，过门后立即读速度"。差分器的行为只有纯 JUnit 数值断言，
   换算公式只有 `PoseSableConversionTest` 与 `SableVelocityUnitsTest` 对独立参照的断言。
   **不要用"速度对了"当作船载传送已跑通的证据。**
   补充边界：`GameTestHelper` 没有造 `ServerPlayer` 的 API（只有 `spawn(EntityType,…)` 与
   `spawnWithNoFreeWill(Mob,…)`），所以**真玩家过门无法用 GameTest 覆盖**；
   现有覆盖是 `ItemEntity` 与 `Zombie`（`LivingEntityTeleportGameTest`）。
2. **差分不是真速度。** 若 Sable 做物理子步，tick 采样得到的是子步末值，等效于"每 tick 平均速度"；
   加速中的船会有 ≤ 1 tick 的相位滞后。这是差分路线的固有代价，不是实现缺陷。
   **但它现在传不到传送**：`b771d60` 之后传送只用 `d' = R·d`（见 3.2/3.3）。
3. **"携带"仍是必要条件，而且现在成了唯一条件。** 相对语义下 `setDeltaMovement(0)`
   只是"相对甲板静止"的**声明**；真正让玩家跟着甲板走的是 Sable 的实体携带
   （每 tick 改写位置）。本 mod **不做重新挂载**，所以**缺少挂载时仍会看到玩家站住后被船开走**
   ——这种失败现在**不能**再用"速度没继承"来解释。
4. **`center` 语义只在采样点有意义。** 差分路径的 `center` 取本次采样的 `position`，
   `at(p)` 在别的点上会带上 `ω × (p − center)`，门离旋转中心很远时误差被 r 放大；
   直供路径更直接——`SableVelocityUnits#pointVelocityToFrame` 把 `angular` 置 0，
   所以 `at(p')` 在非采样点**退化成纯平移**。这是"点速度"方案的固有代价。
5. **（已修复，原文"已知风险、尚未修复"作废）tracker 曾经是静态单例。**
   【代码】现在 `SableCompat` 有 `CLIENT` / `SERVER` 两份 `Side`，每份各持
   `InterestRanges` + `SubLevelRefreshPolicy` + `PoseDiffVelocityTracker`；
   索引 `CACHE` 仍是两侧共用的 `ConcurrentHashMap`（并发读写安全），
   但**服务端直供另有一份 `SERVER_ACCESS`**，避免客户端扫描覆盖服务端的 access。
   - 去重键 = "侧 + tick"：每侧一个 `SubLevelRefreshPolicy` 实例，`lastDecidedTick` 是实例字段。
   - 专用服务器：只有服务端 tick 调用，符合 4.9 的单线程假设。
   - 集成服务器（单机）：两个调用点都会跑，但各自落到自己那一份 `Side`，不再互相污染 dt。
   - 依据：`SableCompat` 的 `Side` record / `CLIENT` / `SERVER` / `sideOf(Level)` / `SERVER_ACCESS`。
6. **穿越判定的参考系问题已在 `PortalCrossingDetector` 里解决**（见 SABLE-INTEGRATION 第 4 节），
   但它与速度是两条独立的链：判定对、速度错，仍然会被甩下；速度对、判定错，根本不会触发传送。
   两者必须一起验收。
7. **骑乘过门没有测试。** `PortalTeleportService#teleport` 在传送前会
   `if (entity.getVehicle() != null) entity.stopRiding();`，理由是 Sable 用 `@WrapOperation`
   包了 `ServerGamePacketListenerImpl.teleport(DDDFF)`，有载具且载具在某子层级里时会按**源船**的
   pose 把 `ClientboundPlayerPositionPacket` 发成 plot 坐标。这行**目前只有代码与注释**，
   没有任何 GameTest 或手测记录（`grep stopRiding src/` 只命中这一行）。

---

## 7. 相关代码索引

| 文件 | 职责 |
|---|---|
| `frame/PoseDiffVelocityTracker` | 差分本体：`observe` / `forget` / `lastKnown` / `prune`，纯类无 Minecraft 依赖 |
| `frame/SableVelocityUnits` | 直供值"每秒 → 每 tick"（`× 0.05`）与点速度 → `FrameVelocity` 的适配 |
| `frame/SubLevelVelocitySource` | 速度来源的接口与契约（`Optional.empty()` = 零速度）；**未注入任何实现** |
| `frame/SubLevelRefreshPolicy` | 每侧一份的刷新决策（`FULL`/`RANGED`/`NONE` + 三个计数） |
| `frame/InterestRanges` | 关注范围的合并 / 裁剪 / 硬上限 |
| `compat/SableCompat` | 采样点（`refresh` → `index` → `observe`）、读取点（`velocityOfSubLevel`/`velocityAt`）、`SERVER_ACCESS`、`describe()` 计数 |
| `teleport/PortalTeleportService` | **不再读参考系速度**：`stopRiding()` → `mapRelativeVelocity(getDeltaMovement())` → `setDeltaMovement` / `DimensionTransition` |
| `portal/PortalTransform` | `mapRelativeVelocity`（`d' = R·d`，传送在用）；`mapVelocity`（扣源侧 → 旋转 → 加目标侧，只剩测试调用） |
| `portal/FrameVelocity` | 速度场值对象：`linear + angular × (p − center)`，构造时防御性拷贝 |

---

## 8. 传送后清除 plot 状态：它和"甲板携带"是同一件事的两半

> 机制细节（反编译出来的实现形状、反射实现、两个调用点）在 [VELOCITY.md](VELOCITY.md) 第 9 节，
> 本节不重复。一句话版本：Sable 每 tick 用缓存里的 plot 坐标 `getContaining(level, plotPosition)`
> 重新查一次船，查到就把实体 `setPos` 回去；同维度传送后那条坐标仍指向旧船，于是"过门后闪回"。

### 8.1 与第 6 节第 3 条互为两半

第 6 节第 3 条说的是：相对语义下 `setDeltaMovement(0)` 只是"相对甲板静止"的**声明**，
真正让玩家跟着甲板走的是 Sable 的**携带**（每 tick 改写位置）。
[VELOCITY.md](VELOCITY.md) 9.1 那条反编译就是这个携带的实现——入口是 `plotPosition`，出口是 `setPos`。

于是两类"过门后不对劲"被区分开：

| 现象 | 归因 | 该改哪里 |
| --- | --- | --- |
| 过门后站住不动，船开走，1 秒后离甲板约 10 格 | 缺**携带/挂载**（第 6 节第 3 条）。传送侧给的是 `d' = R·d`，本来就不负责世界动量 | 不是速度公式的问题；要看目标侧能否重新被船携带 |
| 过门后 1 tick 内被"吸"回原来那条船 | plot 状态残留（[VELOCITY.md](VELOCITY.md) 9.2） | `SableCompat#clearPlotPosition`（8.2） |

两者都**不是**"速度没继承"。所以不要再拿"调 `mapVelocity` 的两项"去修它们——
那样只会把第 3.3 节记的"反向射出 / 速度翻倍"重新引回来。

### 8.2 清的理由与代价

- **理由**：同维度传送后，"我在哪艘船"这条状态仍指向旧船，而实体已经在门另一侧。
  两条事实在下一次 `updateSubLevelPosition` 相遇时，Sable 会按**旧事实**执行（`setPos`）。
  清掉 `plotPosition` 等于告诉 Sable"这条实体当前不挂在任何船上"，下一 tick 它什么都不做。
- **代价（【推断】，未实测）**：清掉之后、客户端移动包把 plot 重新设上之前，实体有 **1 tick 左右**
  不在携带里。若实体此刻**仍然真的站在那条船上**（例如同船两门、同维度），这一 tick 的船体位移
  不会传给实体——表现为"过门时轻轻一顿"。当前实现里这个场景**构造不出来**（见 8.3），
  所以它只是放开"同维度船载门"时需要重新评估的风险，不是现在的缺陷。
- **为什么写在传送之后**：`changeDimension` 可能返回 null（实体被移除 / 维度拒绝），
  传送前清会把一个仍站在船上的实体从携带里摘掉，而传送并没有发生。见
  [VELOCITY.md](VELOCITY.md) 9.4。

### 8.3 当前实现里"同维度 × 船载"构造不出来

【代码】两条建门入口都不支持这个组合：

- **门框方块**：同一维度里完成第二扇门会被当作"重选"——覆盖 `awaiting` 并作废 `fresh`
  （`PortalFrameBlock#selectCorner`），所以**配对的两扇门必须分属两个不同维度**；
- **`/aeroportal create`**：两侧固定 `PortalEndpoint.world(...)`（`AeroPortalsCommand#create`），
  根本没有子层级端点。

结论：**船载门在当前实现里必然是跨维度门；同维度传送必然发生在两扇世界门之间。**
这条直接影响验收怎么做：要验"同维度不闪回"，动作是
"玩家先站上船（拿到 plot 状态）→ 走进一扇**世界门**"，而不是"过船上的那扇门"。
见 [MANUAL-ACCEPTANCE.md](MANUAL-ACCEPTANCE.md) 验收项 E。

### 8.4 与 `stopRiding()` 的关系

两者都在 `PortalTeleportService#teleport` 里，都在防"Sable 的最后一次干预把实体摆回去"，
但打的是两条不同的链：

| 动作 | 目标 | 漏了的表现 |
| --- | --- | --- |
| `stopRiding()`（3.2 节） | Sable 对 `ServerGamePacketListenerImpl.teleport(DDDFF)` 的 `@WrapOperation` 改写（按**源船** pose 换算坐标包） | 骑载具过门后被拉回原船 / 位置瞬移 |
| `clearPlotPosition()`（8.2） | Sable 每 tick 的 `updateSubLevelPosition` 重投影 | 过门后闪回（**不骑载具也会发生**） |

两条都**没有实测证据**：`stopRiding` 只有代码与注释（3.2 节已注明），
`clearPlotPosition` 只有反编译推理（[VELOCITY.md](VELOCITY.md) 9.5）。

