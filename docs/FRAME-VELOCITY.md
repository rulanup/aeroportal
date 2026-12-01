# 移动门的速度继承（frame velocity）

状态：**已实现并接线**。传送路径两侧都取参考系速度，差分器由 `SableCompat` 的每 tick 采样驱动。

- 本文描述的是**代码里现在的行为**，不是设计方案。
- 本轮只改文档，**没有运行构建、没有重跑测试**；文中提到的测试名是既有的、用于定位行为约定的用例。
- 相关：[SABLE-INTEGRATION.md](SABLE-INTEGRATION.md)（姿态接入本身）。

---

## 1. 问题定义：门跟着船动时，过门为什么必须继承速度

传送的本质是**在两个参考系之间搬运一个物体**。位置搬对了只保证"落在门里"，速度搬错了表现为物理不连续。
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
这就是接线时两侧都传真实速度、而不是只传一侧的原因。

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
- 高速船（> 0.5 格/tick）下，速度误差在一 tick 内就超过一格，跨维度时的区块票据（`TicketType.PORTAL`）
  以落点为中心，落点偏差会连带影响加载范围。

---

## 2. 数据来源：为什么是差分

`Pose` 只有 `position` + `rotation`，**没有速度**。而 Sable 的 `SubLevelAccess` **只提供姿态、不提供速度**
（`logicalPose()` / `lastPose()`，没有任何线速度/角速度入口）。所以当前唯一可行的来源是姿态差分。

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
  本实现对它的约定是**返回 ZERO 且不覆盖基准样本**（见 4.2），于是表现为"这一次过门没继承速度"，
  而不是服务端崩溃或速度变成天文数字。

> 现状注记：采样发生在 `SableCompat#refresh` 里，而 `refresh` 在服务端（`AeroPortals#onServerTick`）
> 与客户端渲染帧（`PortalRenderHook#onRenderLevel`）两处都被调用，共用同一个静态 tracker。
> 专用服务器上只有前者；**集成服务器（单机）上两者都会跑**。这一点的风险写在 6.5。

### 2.3 dt 必须用单调计数器，不要用 `level.getGameTime()`

不同维度 / 不同 `ServerLevel` 的 gameTime 起点不同，跨维度时差值可能变成负数
（→ 返回 ZERO，静默丢速度）或巨大值（→ 速度被除成接近 0）。

正确做法是一个单调递增的 tick 计数。当前接线里：

- 服务端传 `MinecraftServer#getTickCount()`——全服唯一、单调递增，符合要求；
- 客户端传 `level.getGameTime()`，它只用于**按 tick 去重**（`refreshedAt`），不参与传送速度。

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

### 3.1 采样

`SableCompat#refresh` 每 tick 枚举一次子层级，对每一个做：

```java
VELOCITY.observe(id, toPose(access.logicalPose()), gameTime);
```

同一个 tick 只采样一次：`refresh` 本身按 `gameTime` 去重（`refreshedAt`），所以重复调用只是一次比较。
姿态先经 `Pose.fromRotatedAbout` 换算成我们的 `Pose`（公式差异见 SABLE-INTEGRATION 2.2），
差分器只看到统一的 `Pose`，不需要知道 Sable 的存在。

### 3.2 读取

`PortalTeleportService#frameVelocity(FrameSpace)`：

```java
if (space instanceof FrameSpace.SubLevel sub) {
    return SableCompat.velocityOfSubLevel(sub.id()).orElse(FrameVelocity.ZERO);
}
return FrameVelocity.ZERO;   // 世界坐标系永远不动
```

`velocityOfSubLevel` 在两种情况下返回 empty：Sable 不在场，或该 UUID 不在当前索引里。
两者都被 `orElse(FrameVelocity.ZERO)` 吃掉——**"取不到"的语义是零速度，不是失败**，
调用方因此不需要为"船刚加载""第一次采样""没装 Sable"分别写分支。

`teleport(...)` 里两侧各取一次：

```java
teleport(level, entity, geometry, destination, destinationDim,
        frameVelocity(srcEndpoint.space()), frameVelocity(dstEndpoint.space()));
```

源侧对应 `sideA ? link.a() : link.b()`，目标侧是另一侧。**不要写反**：源侧要减、目标侧要加，
写反的表现是"过门后速度翻倍"或"过门后完全静止"。

### 3.3 映射

`PortalTransform#mapVelocity(src, dst, p, v, srcFrame, dstFrame)`：

```java
Vector3d relative = new Vector3d(v).sub(srcFrame.at(p));
Vector3d mapped   = rotateDirection(src, dst, relative);
return mapped.add(dstFrame.at(mapPosition(src, dst, p)));
```

注意目标侧的 `at(...)` 用的是**映射后的位置**，不是源位置——速度场是位置相关的，
用错位置会让远离旋转中心的门出现固定偏移。

### 3.4 为什么 `lastKnown` 要单独缓存

调用方（传送服务）在一个 tick 内可能查多次同一个参考系，而样本已经被本次 `observe` 覆盖成当前姿态了，
"用两个样本现算"只能得到 `dt = 0`。所以 `PoseDiffVelocityTracker` 在算完之后把结果单独存一份
（`lastVelocity`），`lastKnown(id)` 直接读它。这既避免重算，也让"这个 tick 的速度"语义明确。

`lastVelocity` 跟着样本一起淘汰（`trim` 里 `retainAll`），否则被裁掉的参考系会留一条永不更新的速度。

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
| 4.9 | 线程 | 单线程使用（无锁） | 见 6.5 的实际风险 |

关于 4.8 再补一句：`FrameVelocity` 本身不带单位，`mapVelocity` 只做加减与旋转，
所以"格/tick"还是"格/秒"不影响映射的正确性，只影响**与 `entity.getDeltaMovement()` 对接的那一步**——
而原版的 `deltaMovement` 就是"每 tick 格"，所以用 tick 为单位最省事，不需要乘 20。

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
- `forget(id)` 丢弃单个参考系的历史；当前接线**没有**在船销毁时调用它——条目靠容量淘汰自然回收。

---

## 6. 未验证与风险

1. **真实 Sable 环境下的端到端未验证。** 从未在装有 Sable / Create Aeronautics 的环境里跑过
   "站在匀速船上过门，过门后立即读速度"。差分器的行为只有纯 JUnit 数值断言，
   换算公式只有 `PoseSableConversionTest` 对独立参照的断言。**不要用"速度对了"当作船载传送已跑通的证据。**
2. **差分不是真速度。** 若 Sable 做物理子步，tick 采样得到的是子步末值，等效于"每 tick 平均速度"；
   加速中的船会有 ≤ 1 tick 的相位滞后。这是差分路线的固有代价，不是实现缺陷。
3. **速度继承是必要条件，不是充分条件。** 过门后玩家还必须被目标侧子层级"携带"（每 tick 跟着甲板走），
   否则下一 tick 就不会被船带着动。那属于 Sable 的实体挂载职责，本 mod 不做重新挂载，
   因此**即使速度继承正确，缺少挂载时仍会看到玩家站在甲板上被落下**。
4. **`center` 语义只在门附近有意义。** `at(p)` 用的是实体位置，门离旋转中心很远时
   （比如长条形船的两端），差分出的 ω 误差被 r 放大。
5. **tracker 是静态单例，而 `refresh` 有两个调用点。** `SableCompat` 的 `VELOCITY` 与索引 `CACHE`
   都是静态的；服务端 tick 与客户端渲染帧共用同一份。
   - 专用服务器：只有服务端 tick 调用，符合 4.9 的单线程假设。
   - **集成服务器（单机）：两个调用点都会跑**，且 `refreshedAt` 的去重用的是两个**不同**的计数器
     （服务端 `getTickCount()` vs 客户端 `level.getGameTime()`），去重基本不会命中。
     后果是同一 tick 可能枚举两次、并且渲染线程与服务端线程并发读写同一个 `HashMap`（`CACHE`）
     与同一个无锁 tracker。这是当前实现的**已知风险，尚未修复**：
     最小改法是按侧分离（服务端与客户端各一份实例），或把去重键改成"侧 + tick"。
6. **穿越判定的参考系问题已在 `PortalCrossingDetector` 里解决**（见 SABLE-INTEGRATION 第 4 节），
   但它与速度是两条独立的链：判定对、速度错，仍然会被甩下；速度对、判定错，根本不会触发传送。
   两者必须一起验收。

---

## 7. 相关代码索引

| 文件 | 职责 |
|---|---|
| `frame/PoseDiffVelocityTracker` | 差分本体：`observe` / `forget` / `lastKnown` / `prune` |
| `frame/SubLevelVelocitySource` | 速度来源的接口与契约（`Optional.empty()` = 零速度）；当前传送路径直接走 `SableCompat`，未注入此接口 |
| `compat/SableCompat` | 采样点：`refresh` 里喂姿态；`velocityOfSubLevel` 读结果 |
| `teleport/PortalTeleportService` | 读取点：`frameVelocity(space)`，两侧各一次 |
| `portal/PortalTransform` | `mapVelocity`：扣源侧 → 旋转 → 加目标侧 |
| `portal/FrameVelocity` | 速度场值对象：`linear + angular × (p − center)` |
