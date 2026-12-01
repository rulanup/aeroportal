# 速度来源（velocity source）

状态：**采样链路（差分 + 直供）已实现；传送侧改用相对语义，不再读参考系速度**（2026-12-01 同步）。
本文描述"过门时速度从哪里来"，以及"怎么证明它是对的"。

> **本次同步的最大变化：传送不再加减参考系速度。**
> `PortalTeleportService#teleport` 现在只有 `d' = R·d`（`PortalTransform#mapRelativeVelocity`），
> 因为 `Entity#getDeltaMovement()` 在 Sable 载具上**不含船速**——旧公式 `R·(d − v_src) + v_dst`
> 扣掉的是一个本来不存在的量。推导、两种失败形态与代码位置见 1.6 节、5.5 节。
> 连带后果：`SableCompat` 的速度出口（`velocityAt` / `velocityOfSubLevel`）与第 4 节的"直供优先"
> 策略**当前没有生产调用方**，只剩单测/GameTest 与调试计数在用（第 4 节末的状态注记）。
> 依据：`git log b771d60`（"map velocity in the portal's relative frame; deltaMovement never
> contains ship speed"）与 `PortalTeleportService.java:191-204`。

- 证据标记：【代码】= 直接读本仓库源码核对过；【反编译】= 用 `javap -c` 反编译 Sable 2.0.6
  （`sable-companion-common-1.21.1-1.6.0` + `sable_rapier-1.21.1-2.0.6`）确认的实现形状；
  【推断】= 由前两者推出来的结论，未实测；【未验证】= 明确不知道，本文不假设。
  【仓库注释】= 结论只来自本仓库的代码注释（它引用了某次反编译，但本轮**没有重跑 javap 复核**）。
- **本次同步只改文档：没有运行 Gradle、没有跑测试**。按仓库约束，构建在远程机执行，
  因此本文任何"能编译"的说法都不成立。
- 相关：[FRAME-VELOCITY.md](FRAME-VELOCITY.md)（速度继承的**语义与动机**，本文不重复推导）、
  [SABLE-INTEGRATION.md](SABLE-INTEGRATION.md)（姿态接入本身）。
  两份文档与本文冲突之处见第 7 节。

---

## 1. 采样链：姿态差分 + Sable 直供（传送已不消费）

> 本节描述 `SableCompat` 如何把姿态/物理状态变成 `FrameVelocity`。
> **注意**：传送路径自 `b771d60` 起不再读取这个速度场（见 1.6、4 节状态注记）。
> 本节的缺陷与代价仍然真实，只是它们现在影响的是"将来重新接线时的取样质量"与 F3 第 6 行，
> 不是"过门速度"。

### 1.1 数据流

```
Sable 子层级
   │  logicalPose()            ← 每 tick 现取，不是缓存值
   ▼
Pose(position, rotation)       ← Pose.fromRotatedAbout 折进 rotationPoint
   │  PoseDiffVelocityTracker.observe(id, pose, tick)
   ▼
FrameVelocity(linear, angular, center)
   │  lastKnown(id)            ← 缓存，同一 tick 内可重复读
   ▼
SableCompat.velocityOfSubLevel(id) : Optional<FrameVelocity>
   │  orElse(FrameVelocity.ZERO)
   ✂ 到此为止：**传送路径已经不再读它**（旧版本还有一跳 frameVelocity → mapVelocity）
   ·
   ·  传送路径现在的实际链路（与上面这条采样链无交集）：
   ·
entity.getDeltaMovement()      ← 「相对载具」的速度，不是世界速度
   │
   ▼
PortalTransform.mapRelativeVelocity(src, dst, d)     ← 只剩一次旋转：d' = R·d
   │
   ▼
entity.setDeltaMovement(d') / DimensionTransition.speed
```

【代码】链路上每一环的落点（采样链与传送链分开列，因为两者**目前没有连接**）：

| 环节 | 文件 |
| --- | --- |
| 姿态换算 | `compat/SableCompat#toPose`（调 `Pose.fromRotatedAbout`） |
| 采样 | `compat/SableCompat#index` → `velocity().observe(...)` |
| 差分 | `frame/PoseDiffVelocityTracker#observe` / `difference` / `angularVelocity` |
| 缓存读取 | `frame/PoseDiffVelocityTracker#lastKnown` ← `SableCompat#velocityOfSubLevel` |
| 直供读取 | `compat/SableCompat#velocityAt` / `velocityOfSubLevel` → `SableVelocityUnits#pointVelocityToFrame` |
| 传送读取 | `teleport/PortalTeleportService#teleport`：`entity.getDeltaMovement()`（**不取参考系速度**） |
| 映射 | `portal/PortalTransform#mapRelativeVelocity`（`d' = R·d`）；`mapVelocity` 仍在，但只剩单测/GameTest 调用 |
| 速度场值对象 | `portal/FrameVelocity`（`at(p) = linear + angular × (p − center)`） |

### 1.2 采样时机：不是"每 tick 无条件采一次"

这一点最容易写错文档，所以按代码逐层说清。

【代码】`SableCompat#refresh(level, tick)` 只有两个调用点：

1. `AeroPortals#onServerTick`（`ServerTickEvent.Post`）→ `refresh(server.overworld(), server.getTickCount())`；
2. `PortalRenderHook#onRenderLevel`（客户端渲染帧）→ 先 `declareInterestAround(level, 相机, 96)`，
   再 `refresh(level, level.getGameTime())`。

`refresh` 内部先由 `SubLevelRefreshPolicy#decide` 决定这一 tick 做不做：

| 决策 | 条件（顺序即优先级） | 采样范围 |
| --- | --- | --- |
| `FULL` | 有 miss 待处理且距上次全量 ≥ 20 tick | 全世界盒 ±3e7 + `indexTrackedShips`（玩家所在的船） |
| `RANGED` | 调用方声明了关注范围 | 只枚举声明的盒子（每盒一次 O(N) 过滤） |
| `FULL` | 索引为空（首帧/换维度） | 全世界盒 |
| `FULL` | 无人声明且距上次全量 ≥ 10 tick | 全世界盒 |
| `NONE` | 同一 tick 已决策过，或以上都不满足 | 不采样 |

只有"真的发生了扫描，且该船出现在枚举结果里"，`index()` 才会对它调一次 `observe`。
**因此 dt 不保证是 1。** 三种实际取值：

- **1 tick**：门在 32 格内时，`PortalTeleportService#handleSide` 每 tick 每条链接每侧声明一个
  32 格盒子（`declareInterestAround`），于是下一 tick 的 `refresh` 走 `RANGED` 并采样到船；
- **10 tick**：无人声明（没有链接、或船不在任何声明范围内）时的周期全量回扫；
- **更大**：船离开所有声明范围后重新回来，dt = 离开的 tick 数。

【代码】还有两个容易漏掉的顺序细节：

- 服务端**声明发生在读取之后**：`handleSide` 只声明、不刷新；`refresh` 在 `AeroPortals` 里。
  于是这一 tick 的 `RANGED` 扫描消费的是**上一 tick** 的声明。门刚建/船刚进范围时，
  第一次采样要等到下一 tick。
- 【推断】服务端"先刷新后传送"依赖**事件注册顺序**：`AeroPortals` 在 mod 构造器里
  `NeoForge.EVENT_BUS.register(this)`，`PortalTeleportService` 在 `ServerStartedEvent` 里注册，
  同优先级下先注册先派发。代码里**没有用 `EventPriority` 固定这一点**，见第 6 节。

### 1.3 dt 的来源

【代码】`PoseDiffVelocityTracker` 不读时钟，只接收调用方传的 `long tick`，`dt = tick − 上次 tick`。

- 服务端：`MinecraftServer#getTickCount()`——全服唯一、单调。
- 客户端：`level.getGameTime()`——只服务于客户端那份 tracker 与按 tick 去重；
  客户端 `lastKnown` **目前没有消费者**（渲染只用姿态，不用速度）。
- 【代码】两侧**各持一份** tracker（`SableCompat.CLIENT` / `SableCompat.SERVER`，`Side` record）。
  这不是洁癖：两个计数器不同源，共用一个实例会让 dt 变成"两个计数器之差"，
  速度被稀释成 0 或直接判负为零。
- 【代码】`dt <= 0` 时返回 `ZERO` 且**不覆盖基准样本**：乱序/重复采样只损失"这一次没继承速度"，
  不会把基准推到更早的 tick 上去制造天文数字。

### 1.4 角速度：四元数相对旋转，不是分量相减

【代码】`PoseDiffVelocityTracker#angularVelocity`：

```java
Quaterniond delta = new Quaterniond(q2).mul(new Quaterniond(q1).conjugate()); // 世界系
if (delta.w < 0.0) delta = negate(delta);                 // 取最短弧，θ ∈ [0, π]
double angle  = 2.0 * Math.acos(clamp(delta.w, -1, 1));
double sinHalf = sqrt(max(0, 1 - w*w));
if (sinHalf < 1e-12) return zero;                         // θ≈0，轴未定义
Vector3d omega = new Vector3d(delta.x, delta.y, delta.z).div(sinHalf).mul(angle / dt);
```

为什么必须是这个形式（每条都有对应单测）：

- **q 与 −q 是同一姿态**。分量相减会把"没动"变成差出 2q 的假旋转，`2·acos(w)` 逼近 2π；
- **非线性**：绕单轴转 θ 时，分量是 `sin(θ/2)`，与 θ 不成正比；
- **顺序**：`q₂ ⊗ q₁⁻¹` 是世界系相对旋转；`q₁⁻¹ ⊗ q₂` 是体坐标系，轴向不同。
  本项目的 `Pose` 约定是"局部 → 世界"，所以取前者；
- **w < 0 取反**：否则 179° 会被读成 181°，轴向翻转；
- **sinHalf 下限**：θ≈0 时轴未定义，`(x,y,z)/sinHalf` 会把浮点噪声放大成任意轴。

### 1.5 `lastKnown` 为什么必须单独缓存

【代码】`observe` 会**先覆盖样本**再算差值。于是"需要时用两个样本现算"这条路在同一 tick 内
第二次查询时必然得到 `dt = 0` → `ZERO`。而 `PortalTeleportService` 在同一 tick 内会为
每一条链接的每一侧各查一次，同一条船可能被查多次。

所以 `observe` 算完把结果写进 `lastVelocity`，`lastKnown(id)` 直接读它：

- 语义明确："这个 tick 的速度"，而不是"现算一次"；
- 省掉重复的四元数归一化 + 两次向量分配；
- `dt = 0` 的分支**不写** `lastVelocity`，所以重复采样不会把有效速度冲成零
  （`lastKnownReturnsTheMostRecentComputedVelocity` 钉住了这条）。

【代码】`lastVelocity` 跟着样本一起淘汰（`trim` 里 `retainAll`，`forget` 里同时删），
否则被裁掉的参考系会留一条永不更新的速度。

【代码】**`lastKnown` 不带时间戳**——这是本链路里最隐蔽的一条：调用方无法判断
"这条速度是几 tick 前的"。船 5 tick 没被采样时，返回的仍然是 5 tick 前那次区间的平均值，
而调用方看起来和"本 tick 的速度"一模一样。见第 2 节第 4 条。

### 1.6 读取与映射：传送用的是相对语义，不是"扣源侧再加目标侧"

【代码】`velocityOfSubLevel(id)` 在两种情况下返回 `empty`：

1. `!SableCompat.isAvailable()`（Sable 不在场）；
2. 服务端条目 `SERVER_ACCESS` 与该 UUID 的 `CACHE` 条目**都没有**（索引里没有这条船：
   刚出现、已被淘汰、或声明范围漏了）。

两者都被 `orElse(FrameVelocity.ZERO)` 吃掉——**"取不到"的语义是零速度，不是失败**。
调用方因此不需要为"船刚加载""第一次采样""没装 Sable""世界坐标系端点"分别写分支。
（注意：这条出口**目前没有生产调用方**，见本节末。）

#### 1.6.1 传送路径的实际代码

【代码】`PortalTeleportService#teleport` 只做一次旋转（第 196–204 行）：

```java
Vec3 delta = entity.getDeltaMovement();
Vector3d newVel = PortalTransform.mapRelativeVelocity(src, dst,
        new Vector3d(delta.x, delta.y, delta.z));
// mapRelativeVelocity = rotateDirection(src, dst, d)：d' = R·d
```

【代码】`PortalTransform#mapRelativeVelocity`（第 98–102 行）函数体只有一句
`return rotateDirection(src, dst, relative);`——它**不接收任何 `FrameVelocity` 参数**，
所以既不会扣源侧、也不会加目标侧，也就不会踩"该在哪一点采样参考系速度"这个坑。

#### 1.6.2 为什么参考系速度整项消掉了（这是本次改动的全部理由）

【代码注释】`PortalTransform#mapRelativeVelocity` 的 javadoc 给出推导：

```
世界速度        w  = d + v_s                （载具把实体抬着走，d 是它自己的位移）
过门后应有      w' = R·(w − v_s) + v_d       （相对速度按两门间的旋转 R 搬过去）
deltaMovement   d' = w' − v_d = R·d
```

关键在于 **`w = d + v_s` 这一步的前提**：Sable 的载具是**靠每 tick 改写实体位置**携带实体的，
不是给实体加速度。`PortalTransform` 的 javadoc 与 `VelocitySemanticsGameTest` 的注释都引用了
反编译结论：`EntitySubLevelUtil#setOldPosNoMovement` 把 `xOld/xo/yOld/yo/zOld/zo` 全设成同一个
位置值，位移在插值层被抹平——**`deltaMovement` 因此停在"相对载具"的数值上，不含船速**。
【仓库注释】这两条结论来自本仓库代码注释所记的反编译结果，**本轮没有重跑 `javap` 复核**。

于是旧公式的实际行为（【代码】`PortalRelativeVelocityTest` 逐条钉住，船速取
`SHIP = 0.5` 格/tick = 10 格/秒）：

| 几何 / 场景 | 旧公式 `mapVelocity` 输出 | 实际表现 |
| --- | --- | --- |
| 两门面对面（`R = I`）、同船 | 0 | **碰巧正确**——这就是缺陷长期没被发现的原因 |
| 两门同基底（`R = diag(−1,1,−1)`）、同船 | `−2·SHIP` | `deltaMovement` 到 2 倍船速，世界速度 **3 倍船速** |
| 面对面 + 目标门静止 | `+SHIP` | 人被**反向射出** 1 倍船速（与船速方向相反） |
| 同基底 + 目标门静止 | `−SHIP` | 又碰巧正确 |
| 船朝人开（源静止、目标在动） | `−SHIP` | 世界速度 2 倍船速，相对甲板以 0.5 格/tick 滑出 |

依据：`PortalRelativeVelocityTest#legacyDoublesShipSpeedForSameBasisPairing`（2 倍 `deltaMovement`、
3 倍世界速度）、`#legacyReversesEjectionOntoStaticDestination`（反向 = 1 倍船速）、
`#legacyCatapultsWhenShipApproaches`（2 倍世界速度）、`#legacyIsAccidentallyCorrectForOpposedPairing`
与 `#legacyIsAccidentallyCorrectForSameBasisStaticDestination`（两处"碰巧对"）。
提交依据：`git log b771d60`。

#### 1.6.3 新语义保证什么、不保证什么

【代码注释】同一段 javadoc 明确写了取舍——这是**知情选择，不是待修 bug**：

- 保证：**相对参考系的轨迹连续**。同船 `d = 0` → 输出 0，人稳稳站在甲板上；
  目标侧静止且 `d = 0` → 输出 0，人**不会**带着船速飞出去。
- 不保证：**世界动量连续**。若将来要"船上的人穿过静止门后被以船速抛出"，公式得改成
  `R·(d + v_s) − v_d`；那样"同船静止"就不再是 0。两者不可兼得。

#### 1.6.4 旧映射入口还在，但只剩测试调用

【代码】`PortalTransform#mapVelocity` 没有被删除，函数体仍是"扣源侧 → 旋转 → 加目标侧"：

```java
Vector3d relative = new Vector3d(v).sub(srcFrame.at(p));       // 扣源侧（p = 实体当前世界位置）
Vector3d mapped   = rotateDirection(src, dst, relative);      // 旋转到目标侧基底
return mapped.add(dstFrame.at(mapPosition(src, dst, p)));      // 加目标侧（用映射后的位置！）
```

它的入参契约是**世界系真实速度**（javadoc 原文："调用方必须传已经含参考系拖带的速度"），
而 `getDeltaMovement()` 恰恰不是这个值——这正是 1.6.2 那组失败形态的来源。
传送路径已改为 `mapRelativeVelocity`；`mapVelocity` 现在只被
`PortalTransformTest`、`PortalRelativeVelocityTest`、`VelocitySemanticsGameTest` 调用
（`grep mapVelocity src/main` 在生产代码里仅命中 `SableCompat` 的注释与 `PortalTransform` 自身）。

两个仍然必须写对的点（改这个函数时）：目标侧的 `at(...)` 用**映射后**的位置
（速度场是位置相关的）；两侧都传 `FrameVelocity.ZERO` 时它必须退化成纯旋转
（`VelocitySemanticsGameTest#testStaticDoorsPreserveSpeedMagnitude` 钉住模长与方向）。

### 1.7 传送前的另一个动作：先 `stopRiding()`

【代码】`PortalTeleportService#teleport` 在算出 `newPos` / `newVel` 之后、真正执行
`teleportTo` / `changeDimension` 之前，先做一次下船（第 206–219 行）：

```java
if (entity.getVehicle() != null) {
    entity.stopRiding();
}
```

**理由（防 Sable 的 teleport 包改写坐标）**，【代码注释】同一段的注释把条件分支写清了：
Sable 用 `@WrapOperation` 包了 `ServerGamePacketListenerImpl.teleport(DDDFF)`，按三种情况分流——

| 条件 | 行为 |
| --- | --- |
| `getVehicle() == null` | 原样调用原版 teleport |
| `getContaining(vehicle) == null` | 原样调用原版 teleport |
| 其余（有载具且载具在某子层级里） | `absMoveTo(世界坐标)` + 手动发 `ClientboundPlayerPositionPacket`（**plot 坐标**） |

第三条分支按**源船**的 pose 做 `transformPositionInverse`；而传送完成后玩家已经不在那艘船上了，
客户端收到的坐标必然是错的，表现是"骑载具过门后被拉回原船 / 位置瞬移"。先 `stopRiding()`
让实体回到第一分支（`getVehicle() == null`），绕开整条改写路径。

两点必须说清：

- **站着的玩家本来就不受影响**（无载具 → 第一分支）。这行防的是"骑着船上的矿车/船过门"。
- **本轮没有测试覆盖这条**：`grep stopRiding src/` 只命中这一行生产代码，`PortalTeleportGameTest` /
  `LivingEntityTeleportGameTest` 都是无载具实体。`GameTestHelper` 也没有骑乘 API，
  真机骑乘过门只能在客户端手测。**别把"代码里有这一行"当成"骑乘过门已验证"。**
- 依据来源需要标注：这一处是目前**工作区里未提交的改动**（`git status` 显示
  `M src/main/java/com/aeroportal/teleport/PortalTeleportService.java`），
  不在 `b771d60` 及更早的提交里。

---

## 2. 差分的固有缺陷

下面每条都是"机制 → 具体数值 → 触发条件 → 代码位置"。数值按 20 TPS、1 格 = 1 m 计。

> **读这一节前先看这句**：这些缺陷是**采样链**的固有代价，而采样链自 `b771d60` 起
> 不再参与传送（见 1.6 / 第 4 节状态注记）。所以本节里"过门后玩家相对甲板漂 X 格"这类后果，
> 描述的是**旧路径**（参考系速度参与映射）下的表现，以及**将来若重新接线**会重新出现的风险。
> 现行 `d' = R·d` 不消费 `FrameVelocity`，这些误差传不到 `setDeltaMovement`。

### 2.1 相位滞后：拿到的是区间平均，落后 dt/2

`linear = (p_T − p_{T−1}) / 1` 是 [T−1, T] 上的**平均**速度，等于 T−0.5 时刻的瞬时速度。
所以严格说不是"≤1 tick 滞后"，而是 **dt/2 的滞后**；dt=1 时是 0.5 tick。

数值：船以 a = 0.10 格/tick² 加速（推进器刚点火的量级），T 时刻真实速度 0.60 格/tick，
差分给 0.55 格/tick。误差 0.05 格/tick = **1 格/秒**；过门后 2 tick 内玩家相对甲板
向后漂 0.1 格，1 秒后漂 1 格（肉眼可见的相对滑动）。

a = 0.02 格/tick²（温和加速）时误差 0.01 格/tick = 0.2 格/秒，1 秒漂 0.2 格——这个量级
**不会**被"看起来正常"的人眼排除，所以不能靠"感觉对了"验收。

触发条件：船在加速或减速（几乎所有真实操船）；匀速时误差为 0，这也是它容易漏测的原因。

### 2.2 dt 平均化：一 tick 内的速度变化被摊平

即使 dt = 1，差分也只保留两个端点的位置差，**一 tick 内发生的任何速度变化都被压成一个数**。
若 Sable 在一 tick 内跑多个物理子步，子步内的峰值完全不可见（只能看到子步末位置）。

数值：

| 一 tick 内实际发生的事 | 真实末速度 | 差分给出 | 后果 |
| --- | --- | --- | --- |
| 0.20 → 0.40 格/tick 加速 | 0.40 | 0.30 | 峰值被削 0.10（25%），过门后慢半拍 |
| 撞墙反弹：+0.30 → −0.30 | −0.30 | ≈ 0（净位移抵消） | **方向与大小全丢**，玩家过门后"贴住不动" |
| 匀速 0.50 | 0.50 | 0.50 | 无误差（所以匀速测试无法暴露本节问题） |

触发条件：碰撞、推进器开关、绳索/约束瞬时受力——即"玩家最需要速度继承正确"的那些时刻。

### 2.3 首帧为零：新出现的船第一个样本不产生速度

【代码】`observe` 首次见到某 id 时只 `remember` 并返回 `ZERO`；`lastKnown` 也还是 `ZERO`
（或旧值）。这是刻意的——没有参照，任何猜测都是错的——但代价是**盲区长度取决于采样路径**：

| 路径 | 第一个样本 | 拿到速度 | 盲区 |
| --- | --- | --- | --- |
| 门在 32 格内（`RANGED` 每 tick） | tick T | tick T+1 | 1 tick |
| 只有周期全量回扫（10 tick） | tick T | tick T+10 | 最坏 20 tick（1 秒） |

数值：玩家恰在 tick T 穿过船上那扇门。源侧速度为 0（本该是 0.5 格/tick），于是
`v − 0` 原样穿过去，玩家以 **0.5 格/tick = 10 格/秒** 冲出静止世界门；若目标侧为零速度，
则玩家过门后原地不动、船开走，1 秒后离甲板 10 格。

触发条件：船刚进入声明范围、船刚被 `indexTrackedShips` 发现、索引条目被淘汰后重新出现
（`INDEX_TTL_GENERATIONS = 400` 代，专用服务器约 20 秒）——这三种情况都重置成"首帧"。

### 2.4 采样不连续：dt 变大，速度被稀释

dt 变大时差分给出的是**整段区间的平均值**，而调用方以为它是"当前速度"。
（`SableCompat#velocityOfSubLevel` 的注释已经承认"采样间隔可能大于 1 tick，返回的是平均速度"，
但`FrameVelocity` 里没有字段能暴露 dt，所以下游看不出来。）

数值：船在 40 tick 内从 0 匀加速到 0.5 格/tick（a = 0.0125），期间因离开声明范围
只采到首尾两点 → 差分给 **0.25 格/tick，正好是当前值的一半**。过门后玩家相对甲板
以 0.25 格/tick（5 格/秒）向后滑，1 秒后 5 格。

同一个 dt 下还有第二种失真：dt 区间内"先加速后减速"（撞一下又稳定）时，平均值可能恰好
接近撞前速度，看起来"对"，但峰值信息永久丢失——**这类错误不会在日志里留下任何痕迹**，
因为返回值本身是合法的。

触发条件：区块卸载/重载、船离开所有声明范围、索引未命中（`missPending` 只保证 20 tick 内
补一次全量）、以及"没有任何链接时只有 10 tick 周期回扫"。

### 2.5 汇总：差分能给出什么、不能给出什么

- 能给出：匀速平移（精确）、绕轴匀速自转（`q₂⊗q₁⁻¹` 精确，dt 小时数值稳定）、
  静止（精确为 0，不是 1e-17 噪声）。
- 不能给出：瞬时速度（滞后 dt/2）、tick 内的峰值与方向反转、首帧速度、
  采样间断期间的速度变化，以及**任何新鲜度信息**。

---

## 3. Sable 直供速度的 API

### 3.1 签名（`javap` 确认，companion 1.6.0）

```
Vector3d getVelocity(Level, Vector3dc pos, Vector3d dest)              // 3 参
Vector3d getVelocity(Level, Vector3d)  /  (Level, Position)            // default，转发到上面
Vector3d getVelocity(Level, SubLevelAccess, Vector3dc pos, Vector3d dest)  // 4 参
Vec3     getVelocity(Level, SubLevelAccess, Vec3)
Vec3     getVelocity(Level, SubLevelAccess, Position)
// 以及 getVelocityRelativeToAir 的同构系列（3 参 / Vec3 / Position）
```

### 3.2 反编译确认的实现形状（`javap -c ActiveSableCompanion`）

**3 参版**：

```
sub = getContaining(level, pos);
if (sub == null) return dest.zero();     // ← 找不到就返回零向量，不抛异常、不返回 null
return getVelocity(level, sub, pos, dest);
```

**4 参版**（两个分支）：

```
pose = access.logicalPose();
if (access instanceof ServerSubLevel sub) {                    // 服务端分支
    body   = SubLevelContainer.getContainer((ServerLevel) level).physicsSystem().getPhysicsHandle(sub);
    linear = body.getLinearVelocity(new Vector3d());
    omega  = body.getAngularVelocity(new Vector3d());
    r      = pose.transformPosition(pos) − pose.position();     // 世界系偏移
    return omega.cross(r, dest).add(linear);                    // ω × r + v
} else {                                                       // 客户端 / 非 ServerSubLevel
    return pose.transformPosition(pos)
             .sub(access.lastPose().transformPosition(pos))
             .mul(20.0);                                        // ← 每 tick 位移 × 20
}
```

（`RapierPhysicsPipeline#getLinearVelocity` 里没有任何缩放，直接把 Rapier 原生值写进 `Vector3d`；
`getVelocityRelativeToAir` 是静态转发到 `SubLevelHelper#getVelocityRelativeToAir`，
后者内部调的仍是上面这条 `getVelocity`。）

### 3.3 由此**已经确认**的四件事

1. **返回的是"该点"的速度，不是质心速度。** 服务端分支显式加了 `ω × r`，其中
   `r = transformPosition(pos) − pose.position()`。这直接回答了任务里"必须查清"的那一条：
   带位置参数的 `getVelocity` 是**点速度**。质心速度只能通过
   `RigidBodyHandle#getLinearVelocity`（sable 本体 API，不是 companion 稳定面）拿到。
2. **旋转中心是 `logicalPose().position()`（刚体姿态原点），不是质心。**
3. **对外单位是"格/秒"（每 tick 换算成每秒）。** 依据是客户端分支写死 `× 20.0`：
   它把"一 tick 的位移"换成"每秒"。服务端分支没有换算，说明作者认为物理量本身也是每秒量纲。
4. **入参 `pos` 是子层级局部（plot）坐标，不是世界坐标。** 依据：`transformPosition` 是
   "局部 → 世界"（本项目 `SableCompat#toSubLevelLocal` 用的正是它的逆
   `transformPositionInverse(world)` 求局部），而 3 参版又把同一个 `pos` 交给
   `getContaining(level, pos)`（Sable 的 plot 网格查询）。两处互相印证。
   **这意味着把实体的世界坐标直接喂进去是错的**：`ω × r` 的 `r` 会算成一个荒谬的大向量。

### 3.4 仍然**不知道**的（本文不假设）

| # | 未知 | 为什么不能靠反编译确定 | 怎么才能确定 |
| --- | --- | --- | --- |
| 1 | 服务端分支到底是不是格/秒 | Rapier 原生是 m/s，Sable 是否做 1 格 = 1 m 的换算在数据文件里，不在字节码里 | 实测：船匀速 0.5 格/tick，读 `getVelocity`，看是 0.5 还是 10 |
| 2 | 刚体姿态原点是否等于质心 | `getLinearVelocity` 是质心速度，而 `r` 从姿态原点量起；两者不重合时 `v(pose.position())` ≠ `v_com` | 实测：让船绕非质心点转，比对 `v(pose.position())` 与 `v_com` |
| 3 | `pos` 到底该传局部还是世界 | 见 3.3 第 4 条，是【推断】而非实测 | 实测：同一艘船上取两个点，看返回的速度差是否等于 `ω × Δr` |
| 4 | 物理子步：读到的是子步末值还是 tick 平均 | 依赖 `SubLevelPhysicsSystem` 的步进时机 | 实测：对比直供值与位置差分值 |
| 5 | 客户端分支的 `×20` 在非 20 TPS 的整合包里是否仍然正确 | 写死常数 | 改 tick 率实测 |
| 6 | 3 参版"找不到子层级"返回零向量，与"速度为 0"不可区分 | 字节码已确认行为，但**语义**上无法区分失败 | 只能靠调用方自己先判 `getContaining != null` |

---

## 4. 两种来源的对比与切换策略

> **状态注记（2026-12-01 同步）**：本节描述的"直供优先、差分兜底"**已经在
> `SableCompat` 内部实现**（`velocityOfSubLevel` 先试直供、失败退回 `lastKnown`；
> `describe()` 里的 `direct=/fallback=` 就是这两条路径的累计计数）。
> 但**传送路径不再消费它**：`b771d60` 从 `PortalTeleportService` 删掉了私有的
> `frameVelocity(...)`，改用 `mapRelativeVelocity`（见 1.6）。
> 于是 `velocityAt` / `velocityOfSubLevel` **目前没有生产调用方**——
> `grep velocityOfSubLevel src/main` 只剩 `SableCompat` 自身与注释；
> `velocityAt` 同理。本节因此是"给将来重新接线时的取舍说明"，不是现状描述。

### 4.1 对比表

| 维度 | 差分（兜底路径） | Sable 直供（主路径，但无生产调用方） |
| --- | --- | --- |
| 语义 | 区间平均速度 | 物理状态里的瞬时速度 |
| 相位 | 滞后 dt/2 | 无 |
| 首帧 | 需要两个样本，第一次为零 | 一次调用即得 |
| 采样间断 | 被平均、被稀释（2.4） | 不受影响 |
| tick 内峰值 | 丢失（2.2） | 保留（若物理子步已算完） |
| 角速度 | 由四元数相对旋转推出，dt 大时误差随之放大 | 物理引擎真值（但需另取 API） |
| 单位 | 格/tick（我们自己定） | 格/秒（`SableVelocityUnits` 注释给出四条反编译证据，需 × 0.05；本次未重跑 javap） |
| 入参 | 只要 `Pose` | 需要 `SubLevelAccess` + `pos` 的**局部**坐标 |
| 失败语义 | `Optional.empty` → `ZERO` | 零向量（与"真静止"不可区分） |
| 依赖面 | 只有 `Pose` 与 JOML | companion 1.6.0（稳定）；`ω` 需 sable 本体 API |
| 可测性 | 纯类，可数值单测 | 需要真实 `ServerLevel` + 物理体，只能实测 |

### 4.2 切换策略：直供优先，差分兜底

【代码】`SableCompat#velocityOfSubLevel` 里的实际顺序（**已实现，不是提案**）。
注意这是"若有人调用它时"的顺序——传送路径已不再调用（见本节状态注记）：

选择顺序（每次查询、每个参考系独立判定）：

1. **直供**：`SableCompat.isAvailable()` 且能拿到该 id 的 `SubLevelAccess`
   （服务端优先 `SERVER_ACCESS`，退回 `CACHE`；见 `SableCompat#accessFor`）→ 调 4 参 `getVelocity`，
   并把 `direct` 计数加一。
2. **差分**：直供不可用（不在场 / 索引 miss / 抛异常）但 tracker 有历史 → 用 `lastKnown`，
   并把 `fallback` 计数加一。
3. **ZERO**：两者都没有（`lastKnown` 在从没采样过时返回 `FrameVelocity.ZERO`）。

三条实现约束（都是"写错了不会报错、只会让速度静默错掉"的那种）：

- **单位换算只做一次，且只放在适配层。** 直供值 `× 0.05` → 格/tick，落在
  `frame/SableVelocityUnits#perSecondToPerTick`（证据见该类注释的"四条互相独立的证据"）。
  不要放进 `PortalTransform` 的任何一个映射函数：那里必须对单位无感，
  否则差分路径会被误乘一次，表现为"静止门过门后速度慢 20 倍"。
- **速度场重建要自洽。** `FrameVelocity` 的契约是 `at(center) == linear`。
  【代码】现行实现（`SableVelocityUnits#pointVelocityToFrame`）的做法是：
  `center` = 被查询的那个**世界点**、`linear` = 该点的直供值 × 0.05、`angular` 置 0——
  因为 `getVelocity` 给的是**点速度**（已含 `ω × r`），再补一项就是重复计算。
  代价写在类注释里：这种速度场**只在采样点精确**，对别的点 `at(p')` 退化成纯平移。
  换句话说，本文早先推荐的"center = 门的世界原点"写法**没有被采用**，
  现行代码把代价转嫁给了"只在锚点精确"，而不是"锚点与 linear 不自洽"。
- **角速度置 0 的误差是可算的**：实体过门时离门面不超过门宽的一半（本项目门是 2×3），
  取 `|Δp| ≤ 1`、`|ω| = 0.02 rad/tick` → 误差 0.02 格/tick = 0.4 格/秒。
  要更准就得反解 `ω`（取两点速度差）或读 `RigidBodyHandle#getAngularVelocity`（非稳定面）。

**不要混用"直供 linear + 差分 ω"**：两者的采样时刻不同（直供是当前物理状态、差分是
上一 tick 的区间平均）。船在旋转时，这会让"门处切向速度"与"门处线速度"来自两个不同时刻，
表现为门转动时玩家过门后被横向甩一下。

**同一 tick 内两侧要用同一种来源**：一侧直供、另一侧差分时，速度场语义不一致，
门在旋转时表现为切向速度跳变。至少要在日志里打出 `src=direct|diff` 以便事后归因。

### 4.3 兜底与失败语义

直供路径必须整体包 `try/catch`：服务端分支里有 `(ServerLevel) level` 强制转型与
`$assertionsDisabled` 断言（容器为 null 时抛 `AssertionError`），任何一个抛出来都不能
把服务端 tick 带崩——与现有 `SableCompat` 的"一律降级为不在场"保持一致。

另外：**不要用 3 参版判断"是否在船上"**。它找不到子层级时返回零向量，与"船静止"不可区分；
本项目已经有 `SableCompat#subLevelAt`（`getContaining`）与索引，判定归属应该走那里。

---

## 5. 怎么验证

### 5.1 现状：F3 叠加层有 6 行，第 6 行就是速度来源计数；日志仍为空

【代码】核对结果（2026-12-01）：

**F3 叠加层是 6 行，不是 5 行。** `client/PortalDebugOverlay` 里 `LINE_COUNT = 6`，
前 5 行是渲染管线计数（`synced portals` / `portals this frame` / `reentrant frames` /
`scissor` / `cross-dim frames + terrain box`），**第 6 行是速度来源计数**：

```
sable direct/fallback: <direct>/<fallback>
```

- 两个数字是从 `SableCompat#describe()` 的字符串里按 `direct=` / `fallback=` 前缀**抠**出来的
  （`PortalDebugOverlay#countAfter`），不是新加的 getter。
- 当 `direct == 0 && fallback > 0` 时行尾追加 **` (fallback only!)`**——这一行要回答的唯一问题
  就是"装了 Sable 却一直走降级"，其余字段（`indexed/full/ranged/skipped/pending`）与降级无关。
- 解析失败（`describe()` 返回 `absent` 或 `describe failed`）时**原样显示整串**，
  而不是显示 `0/0`：把"解析不出来"伪装成"计数为零"正好会造成这条日志想避免的误判。
- 【代码】`SableCompat#describe()` 现在返回
  `sable=present indexed=… lastHits=… full=… ranged=… skipped=… pending=… direct=… fallback=…`
  ——直供/差分计数在 `velocityOfSubLevel`/`velocityAt` 里累加。

**但"速度数值"仍然没有任何一处打印**：

- `AeroPortals` / `PortalTeleportService` / `SableCompat` 里没有一处打印速度向量；
- `AeroPortalsCommand` 仍然没有速度相关子命令（`grep -i velocity src/main/java/com/aeroportal/command` 零命中）；
- `gametest/VelocityDiagnostics` **存在但未接线**：它提供了格式（`[velocity] cross …`）与开关
  （系统属性 `aeroportal.velocityDebug`），但 `grep VelocityDiagnostics src/main` 只命中它自己与
  `VelocitySemanticsGameTest`——`PortalTeleportService#teleport` 里**没有**那三行调用。

所以第 5 节的第一步仍然不是"去看日志"，而是**把 `VelocityDiagnostics` 接上（或另加一条可开关的日志）**。
建议的注入点与理由：

| 注入点 | 能覆盖 | 为什么选它 |
| --- | --- | --- |
| `PortalTeleportService#teleport` | 映射前后的 `deltaMovement`（现行语义下只有一次旋转） | 这是**唯一**消费点，能同时看到"进"与"出"；也是 `VelocityDiagnostics` 注释里预留的三行位置 |
| `SableCompat#velocityOfSubLevel` / `velocityAt` 返回前 | "取到零 / 取到陈旧值 / 取到正常值"三种情形 | 采样链的出口，`orElse(ZERO)` 的降级发生在这里；但**现行传送不经过它**，接了也只在 F3 计数与将来重接线时有用 |

**注意格式已经随语义变了。** `VelocityDiagnostics` 现在的记录结构是
`Crossing(entity, srcDim, dstDim, pIn, vIn, vSrc, vDst, pOut, vOut, srcSource, dstSource)`，
输出行是：

```
[velocity] cross entity=<uuid> src=<dim> dst=<dim> p_in=(x,y,z) p_out=(x,y,z) v_in=(x,y,z) v_src=(x,y,z) v_dst=(x,y,z) v_out=(x,y,z) src_v=direct|fallback|world|none dst_v=…
```

- `p_out` 与 `src_v`/`dst_v` 是文档旧版没提的三项：不给落点就核对不了"目标侧速度在哪个点采样"，
  不给来源标记就分不清"直供"与"降级"。
- 向量固定三位小数、`Locale.ROOT`（避免区域设置把小数点写成逗号让 `grep` 失效），
  `-0.0` 折成 `0.0`——否则"同为零却长得不一样"会制造假差异。
- 格式由 `VelocityDiagnostics#format` 提供、由 `VelocitySemanticsGameTest` 断言，
  但**没有生产调用方**（见上）。

`age`（距上次有效采样的 tick 数）仍是**未实现的必要字段**：`FrameVelocity` 本身不带时间戳
（1.5 节），没有它就分不清"0.25 是当前速度"还是"0.25 是 40 tick 的平均值"。
`VelocityDiagnostics` 也**没有**这个字段——它记的是 `v_src`/`v_dst` 的**来源标记**，不是新鲜度。

### 5.2 判据：什么叫"继承速度是对的"

**现行语义下的核心判据**（`d' = R·d`）：

> 过门前后，实体**相对参考系**的速度不变，且模长守恒。
> 即 `d_out == R · d_in`（`R` 是两门基底间的刚体旋转，行列式 +1，不缩放）。

这条判据的写法与旧版等价（两边同时减去参考系速度后相消），但**结论完全不同**：
旧版要求 `v_out` 里出现船速，新版要求 `v_out` 里**恰好没有**船速。
照旧版的直觉去验收新版实现，会把"正确的 0"判成"漏加目标侧"。

依据：`PortalRelativeVelocityTest#equalsPortalRotationOfRelativeVelocity`（逐分量等于
`rotateDirection`）、`#preservesSpeedMagnitude`、`#roundTripIsIdentity`；
以及 `PortalTransform#mapRelativeVelocity` 的 javadoc 推导。

可操作的辅助判据（前三条打**采样链**，第四条打**传送 + 挂载**）：

1. `dt` 必须 = 1（门在 32 格内、有链接时）。出现 `dt > 1` 就说明采样间断，
   此时的速度是平均值，不能用来判定精度。
2. 匀速 0.5 格/tick 的船：`linear.length()` ≈ 0.5（**不是 10**）。看到 10 就是
   格/秒没乘 0.05；看到 0.025 就是乘了两次。
3. 船每 20 tick 转 90°：`|angular|` ≈ 0.0785 rad/tick。
4. 过门后 20 tick 内，玩家相对目标门原点的位移 < 0.05 格（"相对静止"的量化版本）。
   注意这一条现在同时依赖**两件独立的事**：`setDeltaMovement` 给了 0（相对语义保证），
   以及 Sable 的甲板携带真的在生效（本 mod 不负责，见 [FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 6 节第 3 条）。
   只满足前者、不满足后者时，玩家会站住然后被船开走。

### 5.3 场景矩阵

**S2/S3 的期望值已按相对语义重写**（旧版按"世界速度加减"写的，与现行代码不符）。
矩阵因此分成两组：S1–S3 验收**传送路径**，S4–S7 打的是**采样链**（差分/直供）的靶子——
采样链目前不参与传送，所以 S4–S7 的失败不会表现为"过门速度不对"，
只会表现为"F3 第 6 行 / 将来接回参考系速度时的取样质量"。

#### 传送路径（现行语义 `d' = R·d`）

| # | 场景 | 期望 | 若失败说明什么 |
| --- | --- | --- | --- |
| S1 | 两侧都是世界门，实体以 0.5 格/tick 穿过 | 模长不变、方向按基底旋转（`R` 是刚体旋转，不缩放） | 映射本身错了（`PortalTeleportGameTest`、`VelocitySemanticsGameTest#testStaticDoorsPreserveSpeedMagnitude` 已覆盖） |
| S2 | 玩家从静止世界门 → 船上匀速门（0.5 格/tick），站着不动 | `deltaMovement = 0`（`d = 0` ⇒ `R·d = 0`）；**过门后由甲板携带**，相对甲板静止 | 若出射 ≈ 0.5 格/tick，说明参考系速度又被加回来了（旧 `mapVelocity` 路径回归）；单位错则是 10 或 0.025 |
| S3 | 玩家从船上匀速门 → 静止世界门，相对甲板静止 | 出射 = 0，落地站住 | 若出现 ≈ 0.5 格/tick 且**方向与船速相反** → 旧公式的"反向射出"（1.6.2 表第 3 行）；同基底几何下可能变成 2 倍 `deltaMovement` / 3 倍世界速度 |
| S3b | 玩家在船上**走**着过门（相对甲板 0.2 格/tick） | 出射 = `R·d`，模长仍是 0.2 | 模长变成 0.7 或 0.2 以外的值 → 又叠上了船速 |
| S3c | 玩家**骑着**矿车/船过门 | 先 `stopRiding()`，不被 Sable 的 teleport 包改写坐标（1.7 节） | 骑载具过门后被拉回原船 / 位置瞬移 → 下船那一步没生效 |

#### 采样链（只影响 `SableCompat` 的速度出口与 F3 计数，不影响传送）

| # | 场景 | 期望 | 若失败说明什么 |
| --- | --- | --- | --- |
| S4 | 船以 a = 0.025 格/tick² 加速，读差分值 | 差分系统性低估 0.0125 格/tick（0.25 格/秒）——区间平均的固有代价 | 明显大于这个量 → 不只是相位滞后，另有 bug |
| S5 | 船绕自身中心转（ω = 0.02 rad/tick），门在距中心 10 格处，读门处的值 | 直供给的是**点速度**：门处 0.2 格/tick；差分给的是完整速度场，`at(门)` 也含切向项 | 直供在锚点以外的点退化成纯平移（`SableVelocityUnits` 已写明这是设计取舍）；差分的切向项完全丢失 → `center` 或四元数取反写错 |
| S6 | 船刚进入 32 格范围的那一 tick 读差分值 | 为零（**已知缺陷**，不是 bug 报告） | 若日志显示 `dt=0/首帧`，符合预期；若显示"速度正确"则说明采样时机与理解不符 |
| S7 | 船开出 32 格 5 秒再回来，读差分值 | 被稀释（`dt` ≈ 100，返回区间平均） | `dt` 远大于 1 而速度看着"正常" → 正是 2.4 描述的静默失真 |

### 5.4 「门在动而人过门后相对门静止」怎么判读

这是最直观、也最容易被误读的现象。**注意判读表已按相对语义重写**：
"被甩下 / 被弹射"在现行代码里的归因与旧版完全不同。

| 观感 | 判读 |
| --- | --- |
| 过门后玩家**站在甲板上，门框/船体在视野里不动**，F3 坐标与船的相对位置保持不变 | 正确（S2 通过）。注意这不是"速度继承"的功劳，而是 `d' = 0` + 甲板携带 |
| 过门后玩家原地不动，船开走，1 秒后离甲板 10 格 | **缺的是挂载，不是速度**：相对语义下 `deltaMovement = 0` 就等于"相对甲板静止"，真正让玩家跟着甲板走的是 Sable 的携带（每 tick 改写位置），不是这一行 `setDeltaMovement`。见 [FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 6 节第 3 条 |
| 过门后玩家以约 10 格/秒冲出静止门，通常撞墙或掉出世界 | 参考系速度被**重新接回**了映射（旧 `mapVelocity` 的"扣掉不存在的量"），即 1.6.2 表第 3 行的反向射出。现行代码不应出现 |
| 过门后玩家贴着甲板**横向**滑走（沿门面切向），位置随时间线性偏移 | 现行语义**不采样**参考系速度，所以这不是"角速度项丢了"。优先查门几何/落点（`mapPosition`）与目标侧是否真的挂着玩家 |
| 玩家以约 200 格/秒射出（`deltaMovement` 模长 ≈ 10） | 直供的格/秒没换成格/tick（`SableVelocityUnits#perSecondToPerTick`）。**注意**：直供当前没有生产调用方，所以这条只可能在"参考系速度重新接回映射"后出现 |

注意"相对门静止"必须**用相对量判定**：世界坐标下玩家与船都在动，
只看玩家坐标"没变"或"变了"都得不出结论。判定式用 5.2 的那条。

### 5.5 这条"未验证的推断"已经变成事实，并驱动了本次改动

【已确认】本文上一版把这条列为【未验证】：`mapVelocity` 扣源侧速度时假设
`entity.getDeltaMovement()` **已经含有船的携带速度**，而 Sable 可能靠"每 tick 直接改写实体位置"
携带实体，于是 `deltaMovement` 仍是 0，`v − srcFrame.at(p)` 变成 `0 − 0.5 = −0.5`。

结论走向是：**这个担心是对的，Sable 确实不给 `deltaMovement` 写船速**，因此修法不是"先还原
世界速度再扣"，而是**整项去掉参考系速度**——`d' = R·d`（`PortalTransform#mapRelativeVelocity`）。
判决依据（都在仓库里可复核）：

| 依据 | 位置 |
| --- | --- |
| 提交信息直接写明 | `git log b771d60`："deltaMovement never contains ship speed" |
| 反编译结论：位置被改写、位移被抹平 | `PortalTransform#mapRelativeVelocity` javadoc 引用 `EntitySubLevelUtil#setOldPosNoMovement`（xOld/xo/yOld/yo/zOld/zo 全设成同一位置值）【仓库注释，本轮未重跑 javap】 |
| 两种失败形态被真值钉住 | `PortalRelativeVelocityTest` 的 `legacy*` 五条（1.6.2 的表格逐行对应） |
| 旧路径为何长期没被发现 | `#legacyIsAccidentallyCorrectForOpposedPairing`：面对面几何下同船场景**碰巧**给 0 |

于是判别方法也跟着变了：**不再需要**同时打印 `v_in` 与 `v_src` 去猜 `carry`。
现在要看的是"出射模长是否等于入射模长"（`R` 是刚体旋转）——
一旦出射里多出约一倍船速，就是参考系速度又被加回来的信号。

**这仍是【未验证】的部分**：没有在真装 Sable 的世界里做"船速 0.5 格/tick、玩家静止过门、
读 `deltaMovement` 是否仍为 0"的实测；上述全部结论都来自代码注释、提交信息与纯数学单测。

---

## 6. 未验证项

按"知道错了会怎么表现"排序。

1. **未验证编译、未跑测试、未跑构建。** 本次同步只改文档；仓库约束是构建在远程机执行，
   本机不运行 Gradle。文中引用的测试名是既有用例，用于定位行为约定，不是本次的执行结果。
2. **端到端从未验证。** 没有在装有 Sable/Create Aeronautics 的环境里跑过
   "站在匀速船上过门 → 立刻读速度"。`PortalTeleportGameTest` 覆盖**静止门**的模长保持；
   `LivingEntityTeleportGameTest` 用 Zombie 覆盖"活体走得通"；`PortalRelativeVelocityTest` 与
   `VelocitySemanticsGameTest` 覆盖**纯数学**。**不要用"速度看起来对了"当作船载传送已跑通的证据。**
   （`GameTestHelper` 没有造 `ServerPlayer` 的 API，真玩家过门无法用 GameTest 覆盖。）
3. ~~**`getDeltaMovement()` 是否含携带速度未知**~~ → **已在 b771d60 定性：不含船速**（见 5.5）。
   现行传送因此不再加减参考系速度。仍未实测的是"真装 Sable 时 `deltaMovement` 是否恒为 0"这一条。
4. **直供的单位已被代码注释"标定"，但本次没有复核。** 3.4 第 1 条说的"服务端分支没有换算、
   1 格 = 1 m 是假设"仍然成立；不过 `frame/SableVelocityUnits` 的类注释给出了**四条互相独立的
   反编译证据**（`EntitySubLevelUtil` 拿到返回值后 `ldc2_w 0.05d` + `mul`；
   `SubLevelPhysicsSystem#tickPipelinePhysics` 的 `dt = 0.05 / substepsPerTick`；
   `updatePose` 把每 tick 位移 ×20；客户端分支同样 ×20），据此判定"格/秒"。
   【仓库注释】这四条**本次没有重跑 javap 复核**，而且结论已经落在生产代码里
   （`perSecondToPerTick`）——所以它不再是"未标定的假设"，而是"有证据但未独立验证"。
5. **直供 `pos` 的坐标系（局部/plot vs 世界）已按"局部"实现**：`SableCompat#sampleVelocityAt`
   先 `pose.transformPositionInverse(worldPos)` 再传。这条是 3.3 第 4 条的【推断】落地成代码，
   仍**没有实测**验证；猜错的后果是 `ω × r` 项荒谬——门离刚体原点远时速度会离谱到肉眼可见。
6. **刚体姿态原点 vs 质心**（3.4 第 2 条）。偏差是 `ω × (com − origin)`，只影响旋转中的船。
   直供把 `center` 设成采样点、`angular` 置 0，所以这条误差现在体现为"非采样点的 `at(p')` 退化成平移"。
7. **采样与读取的 tick 内顺序**（1.2）依赖事件注册顺序，没有用 `EventPriority` 固定，
   也没有测试钉住。**但传送已经不读速度**，所以顺序反了不再影响过门结果；
   它现在只影响"某次 `velocityOfSubLevel` 调用拿到的是本 tick 还是上一 tick 的差分值"。
8. **`lastKnown` 无时间戳**（1.5）。当前没有任何机制能让调用方发现"这条速度是 5 tick 前的"；
   5.1 里说的 `age` 字段仍未实现，`VelocityDiagnostics` 也没有它（它记的是来源标记）。
9. **索引淘汰会重置成"首帧"**：`INDEX_TTL_GENERATIONS = 400` 代之后 `evictStale` 对两侧调
   `forget` 并删掉 `SERVER_ACCESS` 条目，下一次采样又是零速度。
   长时间运行的服务器上这是周期性出现的一次"差分无历史"。同样地，传送已不消费速度，
   所以它不再是"周期性漏继承"。
10. **切换策略（第 4 节）已实现，但已无消费方**：`SableCompat#velocityOfSubLevel` 里
    "直供优先、差分兜底"是真的（并有 `direct=/fallback=` 计数）；但传送路径在 `b771d60` 之后
    不再读取参考系速度，所以这两条路径当前**只被单测与 F3 第 6 行使用**。
    `AeroPortalsConfig` 仍是 5 个键、没有速度相关项。
11. **Sable 版本的稳定性**：`javap` 针对 2.0.6 / companion 1.6.0 确认；
    `RigidBodyHandle`、`SubLevelPhysicsSystem` 属于 sable 本体 API，不是 companion 稳定面。
12. **`VelocityDiagnostics` 未接线**（5.1）。格式与开关都有、也有 GameTest 覆盖格式，
    但 `PortalTeleportService#teleport` 里没有调用点，所以 `-Daeroportal.velocityDebug=true`
    目前**不会**产出 `[velocity] cross` 行。
13. **骑乘过门没有测试**（1.7）。`stopRiding()` 只有代码与注释，没有 GameTest / 手测记录。

---

## 7. 与既有文档的差异（本次已同步 [FRAME-VELOCITY.md](FRAME-VELOCITY.md)）

读代码核对后，[FRAME-VELOCITY.md](FRAME-VELOCITY.md) 有四处结论已过期。**本次同步已按此清单
逐条改掉那四处**，下表保留为"改了什么、依据在哪"的记录：

| 位置（改前） | 文档说法 | 代码现状 | 依据 |
| --- | --- | --- | --- |
| 2.2 现状注记、6.5 | 两侧共用同一个静态 tracker，是"已知风险、尚未修复" | 已修：`SableCompat` 有 `CLIENT`/`SERVER` 两份 `Side`，各持 `InterestRanges` + `SubLevelRefreshPolicy` + `PoseDiffVelocityTracker` | `SableCompat.java` 的 `Side` record 与两个静态常量；类注释"两侧的计数器不能混用（这是本次顺手修掉的既有缺陷）" |
| 3.1 | "`refresh` 每 tick 枚举一次子层级" | 现在是**按需范围 + 10 tick 周期回扫 + miss 触发的强制回扫**，同 tick 还会去重，**不是每 tick** | `SubLevelRefreshPolicy#decide`（`DEFAULT_FULL_SCAN_INTERVAL_TICKS = 10`、`DEFAULT_FORCED_SCAN_INTERVAL_TICKS = 20`）；`SableCompat#refresh` 的 `Mode.NONE` 早退 |
| 5 末条 | "`forget` 当前接线没有调用" | `evictStale` 在淘汰索引条目时对**两侧**都调 `forget` | `SableCompat#evictStale`：`CLIENT.velocity().forget(id)` + `SERVER.velocity().forget(id)` |
| 2.2 | 采样时刻用 `getGameTime()` 去重 | 服务端用 `getTickCount()`、客户端用 `level.getGameTime()`，**去重键是"侧 + tick"**（每侧一个 `SubLevelRefreshPolicy` 实例，`lastDecidedTick` 各记各的） | `AeroPortals#onServerTick`（`getTickCount()`）、`PortalRenderHook#onRenderLevel`（`getGameTime()`）、`SubLevelRefreshPolicy#decide` 首行 |

另外两条在同步时顺带核对过、**不是**过期结论：

- `PoseDiffVelocityTracker` 与 `SubLevelPoseSource` 的类注释里引用了
  `docs/FRAME-VELOCITY.md` / `docs/SABLE-INTEGRATION.md`，两份文档都存在，引用有效。
- FRAME-VELOCITY 5 节的"默认容量 256"仍然正确（`PoseDiffVelocityTracker#DEFAULT_MAX_ENTRIES`）。

---

## 8. 代码索引

| 文件 | 与"速度来源"的关系 |
| --- | --- |
| `frame/PoseDiffVelocityTracker` | 差分本体：`observe`/`forget`/`lastKnown`/`prune`，纯类无 Minecraft 依赖 |
| `frame/SableVelocityUnits` | 直供值"每秒 → 每 tick"（×0.05）与点速度 → `FrameVelocity` 的适配；纯类，无 MC/Sable 类型 |
| `frame/SubLevelVelocitySource` | 速度来源接口（`Optional.empty()` = 零速度）；**当前无调用方**，传送路径也不经过它 |
| `frame/SubLevelPoseSource` | 姿态来源接口，同样未接线；注释说明"语义未定前不固化" |
| `frame/SubLevelRefreshPolicy` | 决定这一 tick 采不采样、采多大范围（`FULL`/`RANGED`/`NONE`，每侧一份） |
| `frame/InterestRanges` | 声明范围的合并/裁剪/硬上限 |
| `compat/SableCompat` | 采样点（`index` → `observe`）、读取点（`velocityOfSubLevel`/`velocityAt`，**当前无生产调用方**）、`SERVER_ACCESS` 与 `describe()` 计数 |
| `teleport/PortalTeleportService` | 传送侧唯一动作：`teleport` 里 `stopRiding()` → `mapRelativeVelocity(getDeltaMovement())` → `setDeltaMovement` / `DimensionTransition` |
| `portal/PortalTransform` | `mapRelativeVelocity`（`d' = R·d`，传送在用）；`mapVelocity`（扣源侧 → 旋转 → 加目标侧，**只剩测试调用**） |
| `portal/FrameVelocity` | `linear + angular × (p − center)`，构造时防御性拷贝 |
| `gametest/VelocityDiagnostics` | 可开关的 `[velocity] cross` 日志格式与开关（`aeroportal.velocityDebug`）；**已接线**，见 9.6（本节原先写的"存在但未接线"已过期） |
| `client/PortalDebugOverlay` | F3 叠加层 6 行，第 6 行显示 `sable direct/fallback: n/m`，`direct==0 && fallback>0` 时追加 ` (fallback only!)` |
| `portal/PortalCrossingDetector` | 与速度**互相独立**的另一条链：判定在门自己的参考系里做，不受速度新鲜度影响 |

---

## 9. 传送后清除 Sable 记在实体上的 plot 状态

> **本节是一条按反编译推理补的防御，没有任何实测证据。** 证据边界写在 9.5，别把这里的结论
> 当成"复现过的 bug 已修好"。验收点见 [MANUAL-ACCEPTANCE.md](MANUAL-ACCEPTANCE.md) 验收项 E。

### 9.1 机制：Sable 每 tick 拿缓存的 plot 坐标重新查一次子层级

【反编译】Sable 2.0.6 的 `entities_stick_sublevels/EntityMixin#sable$updateSubLevelPosition`
在实体 tick 里执行：

```java
if (plotPosition != null) {
    sub = getContaining(level, plotPosition);
    if (sub == null) setTrackingSubLevel(null);
    else setPos(sub.logicalPose().transformPosition(plotPosition));   // ← 把实体摆回船
}
```

**关键点：它每次都用缓存的 `plotPosition` 重新查子层级，不是缓存引用。**
"这条坐标现在还落在哪艘船上"每 tick 重新回答一次，"实体该在哪"由答案反算。
判定依据是 plot 网格（`SubLevelContainer#getPlot` 的 O(1) 查表），
不是实体的当前世界坐标——所以实体已经被搬到别处，这个判断照样成立。

### 9.2 两条后果：跨维度天然安全，同维度闪回

| 传送类型 | `plotPosition` 指向 | 下一 tick 发生什么 | 观察到的现象 |
| --- | --- | --- | --- |
| 跨维度 | 旧维度里那条船 | 新维度里 `getContaining(level, plotPosition)` 查不到 → `setTrackingSubLevel(null)` | 自动清空，**天然安全** |
| 同维度 | 旧的那条船（还在同一个 `level` 里） | 查到 → `setPos(船姿态 · plot)` | **过门后闪回**：人刚落到目标门，下一 tick 被摆回旧船 |

【反编译】**谁设置 `plotPosition`：只有 `sable$plotLerpTo`**（内部调 `sable$setPlotPosition`）。
普通实体（掉落物、僵尸、矿车）一般是 `null`，所以既有的同维度用例一直绿——它们身上从来没有这条状态可被重放。
**真正会撞上的是玩家**：客户端移动包会给他设 `plotPosition`。

### 9.3 修法：`SableCompat#clearPlotPosition`

【代码】`compat/SableCompat#clearPlotPosition`（`SableCompat.java:782-797`）：

```java
Class<?> extension = Class.forName(
        "dev.ryanhcode.sable.mixinterface.entity.entities_stick_sublevels.EntityStickExtension");
if (!extension.isInstance(entity)) return;                        // 不是这个接口的实现就什么都不做
extension.getMethod("sable$setPlotPosition", Vec3.class).invoke(entity, new Object[]{null});
```

四条实现约束，每条都有具体理由：

- **为什么必须反射**：`EntityStickExtension` 在 **Sable 主 jar** 里，
  而我们的编译期依赖只有 companion（`build.gradle`：`jarJar(api('dev.ryanhcode.sable-companion:...'))`）。
  对着它直接编译等于把主 jar 也变成编译期依赖——而那正是项目刻意不要的耦合。
- **取不到就静默降级**：类名 / 方法名 / 包名都随 Sable 版本变（这是 Sable 的 mixin 接口，不是稳定面）。
  `catch (Throwable)` 之后什么都不做：**"清不掉"必须比"抛异常打断传送"好**，
  这条约束与整个 `SableCompat` 一致（兼容层不许因为另一个 mod 的类加载问题把主 mod 带崩）。
- **先 `isInstance` 再 `invoke`**：没装 Sable 时 `Class.forName` 直接抛并被吞；
  装了别的版本时类可能在那儿但不是这个实体的接口，此时 `invoke` 会抛 `IllegalArgumentException`。
  提前判断省一次异常构造，也让"这个实体没有该扩展"这条路径没有任何反射开销之外的成本。
- **成本**：一次 `Class.forName` + 一次 `getMethod` 发生在**每次传送**（不是每 tick）。
  【推断】类加载只发生一次、方法查找也有 JVM 缓存，真实开销可忽略；**本轮没有测过**。

【代码】两个调用点都在 `PortalTeleportService#teleport`：

| 分支 | 行 | 时机与理由 |
| --- | --- | --- |
| 同维度 | 269-271 | `teleportTo` / `setDeltaMovement` / 朝向都设完之后、`samples.put(...)` 之前。落点已定，采样立刻刷新，避免下一 tick 的线段横跨两扇门 |
| 跨维度 | 290-295 | `changeDimension(...)` **返回非 null 之后**。注释写明"新维度查不到旧船的 plot，天然安全，清一下更稳"：万一 `changeDimension` 把实体的 Sable 扩展状态一起带过去，也不会被拉回 |

`changeDimension` 返回 null（实体无法迁移）时**不清**——那种情况实体还在原地，
清掉 plot 状态反而会让一个仍站在船上的实体失去携带。

### 9.4 为什么写在"传送之后"而不是"传送之前"

【推断】传送之前清，会让实体在**同一 tick 的剩余部分**就失去携带；而 `teleportTo` 只是离散地改坐标，
没有"传输中"的中间态。对同维度分支两者等价（落点已经算好），差别只在失败路径：
`changeDimension` 可能返回 null（实体被移除 / 维度拒绝），此时传送前清把一个仍在船上的实体
从携带里摘了出来，而传送并没有发生。两个调用点都放在"确认已经搬过去"之后，语义上更保守。

### 9.5 证据状态（本节最重要）

- 【反编译】9.1 的实现形状与"每 tick 重查 `getContaining`"来自**主代理对 Sable 2.0.6 的反编译**；
  **本轮没有重跑 `javap` 复核**。
- 【代码】`clearPlotPosition` 的类名、方法名、参数类型、两个调用点与它们的相对顺序，
  已回读源码逐条核对（`SableCompat.java:782-797`、`PortalTeleportService.java:260-297`）。
- 【未验证】以下**全部没有实测证据**：
  1. 真玩家同维度过门后是否真的发生过闪回——**这是推理出来的风险，不是复现出来的 bug**；
  2. 反射在当前 Sable 版本上是否真的命中（成功与否完全静默，没有日志）——本机只有 companion jar，
     无法对着主 jar 验证签名；
  3. 清掉之后、客户端移动包重新设上 plot 之前，玩家是否会短暂脱离甲板携带（8.x 节在
     [FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 8 节讨论了这个风险）；
  4. 反射失败时会不会有其他副作用（预期没有：失败路径只有 `catch` + return）。
- 因此这条改动**不能**表述成"修好了实测到的 bug"，只能说"按反编译推理补了一处防御"。

### 9.6 顺手核到的一处已过期结论（只在此记录，未改正文）

【代码】本文 5.1 节与第 6 节第 12 条都写着"`VelocityDiagnostics` 存在但未接线 /
`-Daeroportal.velocityDebug=true` 目前不会产出日志"。**这条已经过期**：
`PortalTeleportService#teleport` 现在有一段 `if (VelocityDiagnostics.enabled())`
（`PortalTeleportService.java:238-253`），会打一行

```
[velocity] cross entity=<uuid> src=<dim> dst=<dim> p_in=(...) p_out=(...) v_in=(...) v_src=(...) v_dst=(...) v_out=(...) src_v=world dst_v=world
```

注意 `src_v`/`dst_v` **恒为 `world`**：传送已改成相对语义、不再读参考系速度，
那是**定义上的零**，不是降级（代码注释也是这么写的）。另外 `build.gradle` 里**没有**
`-PvelocityDebug` 这类开关，这个属性只能作为 **JVM 参数**给到客户端进程——见
[MANUAL-ACCEPTANCE.md](MANUAL-ACCEPTANCE.md) 第 0.2 节。

