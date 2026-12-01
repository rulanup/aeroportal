# 移动门的速度继承（frame velocity）

状态：**设计 + 骨架代码，未接线；本地未编译（构建在远程机），数学只经纯 JUnit 断言，未在真实船体 / 真实 Sable 上验证。**

关联文档：[SABLE-INTEGRATION.md](SABLE-INTEGRATION.md) 的问题清单第 4 条（传送路径速度场恒为零）与 2.8 节（速度场）；
本文只解决"过门时该给实体什么速度"，不解决"穿越判定用世界坐标"（同文档问题 6，另案）。

---

## 1. 问题定义：门跟着船动时，过门为什么必须继承速度

传送的本质是**在两个参考系之间搬运一个物体**。位置搬对了只保证"落在门里"，速度搬错了表现为物理不连续。
当前实现（`PortalTeleportService#teleport`）两侧都传 `FrameVelocity.ZERO`，于是 `PortalTransform#mapVelocity`
退化成"纯旋转"：模长不变、方向按门基底旋转。静止门下这是对的；门挂在移动的子层级（船）上就出现两类症状。

### 1.1 症状 A：目标门在动 → 人被门甩下

船速 0.5 格/tick（= 10 格/秒），玩家站在静止世界里的 A 门前面、世界速度为 0，穿过 A 门到 B 门（B 门装在这条船上）。

| 量 | 不做速度继承（现状） | 做速度继承 |
| --- | --- | --- |
| 出射世界速度 | `R·(0 - 0) + 0 = 0` | `R·(0 - 0) + v_船 = 0.5 格/tick` |
| 一 tick 后玩家与甲板的相对位置 | 甲板前进 0.5 格，玩家原地 → 相对后退 0.5 格 | 相对静止 |
| 观感 | 玩家"被门甩下"，站在原地看着船开走 | 玩家落在甲板上跟着走 |

这就是"穿门后相对目标船本应静止，世界速度却丢掉了"的那一半：丢掉的是**目标侧**的参考系速度。

### 1.2 症状 B：源门在动 → 人带着世界速度飞出

反过来，玩家站在船上（世界速度 = 0.5 格/tick）穿过船上的门，落到静止世界的门。

- 不扣源侧速度：出射速度 `R·0.5` ≈ 0.5 格/tick，玩家以"被弹射"的姿态冲出去。
- 扣掉源侧速度：出射 `R·(0.5 - 0.5) + 0 = 0`，玩家落在门口站着。

注意"扣源侧"和"加目标侧"不是可选项的两个分支，而是**同一次映射的两半**（`mapVelocity` 已经是这个语义，
见 `testSourceFrameVelocityIsSubtracted` / `testFrameVelocityIsAdded`）。只做一半比不做更糟：
只扣不加 → 相对目标船后退；只加不扣 → 速度翻倍。

### 1.3 角速度：为什么不能只搬线速度

门离旋转中心越远，切向速度越大。取 ω = 0.02 rad/tick、门在距中心 r = 10 格处：

```
|v_切| = |ω × r| = 0.02 × 10 = 0.2 格/tick（= 4 格/秒）
```

只继承线速度（甚至只继承"中心点的速度"）时，这个 0.2 格/tick 完全丢失，玩家过门后立刻相对甲板横向滑走。
更糟的是**落点选择**：`FrameVelocity.at(p)` 的取值随 p 变化，所以必须在**实体实际位置**上求速度场，
而不是在门原点或船中心求一个标量速度再套给所有实体。

### 1.4 不继承的次生影响

- `changeDimension` 的 `DimensionTransition` 里带的初速度是实体进入目标维度的唯一初值；
  传 0 等于让玩家以"自由落体"进入目标维度，若目标门开在船甲板上方，玩家会先掉下去再被甲板接住。
- 高速船（> 0.5 格/tick）下，速度误差在一 tick 内就超过一格，跨维度时的区块票据（`TicketType.PORTAL`）
  以落点为中心，落点偏差会连带影响加载范围。

---

## 2. 数据来源分析

`Pose` 只有 `position` + `rotation`，**没有速度**（`portal/Pose.java`）。要得到 `FrameVelocity` 只有两条路。

### 2.1 路线 A：两次 Pose 采样差分

```
linear  = (p₂ - p₁) / dt
angular = axis(Δq) · angle(Δq) / dt,   Δq = q₂ ⊗ q₁⁻¹
center  = p₂
```

**采样时机是这条路线的全部难点。** 两个候选：

| 采样位置 | 频率 | 优点 | 代价 |
| --- | --- | --- | --- |
| 服务端 tick（`ServerTickEvent.Post`） | 20 Hz | 与实体运动、与穿越判定同一个 tick；无渲染竞态 | 差分是 tick 平均值，物理子步的高频成分被抹掉；dt 只能取整数 tick |
| 客户端渲染帧 | 60–240 Hz | 频率高、能贴近物理子步 | 姿态通常已按 partialTick 插值 → 差分得到的是"插值速度"，在插值端点附近会明显失真；渲染线程与服务端 tick 线程共享 Pose 写入 → 读到半更新值；帧率参与物理量计算 |

**结论：传送只用服务端 tick 采样，渲染帧一律不参与。** 理由不是"哪个更准"，而是**可重复性**：
帧率会随整合包、分辨率、机器负载变化，若帧差分进了传送逻辑，同一个存档在不同机器上过门速度不同，
这种 bug 无法用 GameTest 复现。

混用两者的具体后果：

- **dt 单位错配**：把"帧差 3 帧"当成"3 tick"除以 20 Hz 的位移，速度差 20/60 ≈ 1/3 倍。
- **采样时刻与判定时刻不同 tick**：`handleSide` 用上一 tick 与本 tick 的世界位置判定穿越，
  若速度来自更早的样本，则"落点速度"对应的是穿越之前的船速，加速中的船会明显偏移。
- **乱序采样**：渲染帧把更旧的 tick 写回同一个 tracker，下一次服务端采样算出 `dt <= 0`。
  本骨架对此的约定是**返回 ZERO 且不覆盖基准样本**（见第 5 节），于是表现为"这一次过门没继承速度"，
  而不是服务端崩溃或速度变成天文数字。

**dt 必须用单调计数器**：不要用 `level.getGameTime()`——不同维度/不同 `ServerLevel` 的 gameTime 起点不同，
跨维度时差值可能变成负数（→ 返回 ZERO，静默丢速度）或巨大值（→ 速度被除成 ~0）。
正确做法是 `ServerTickEvent` 里自增一个 `long`，全服唯一。

### 2.2 路线 B：Sable 直接提供速度

如果 Sable 暴露 `velocity`（线速度 + 角速度 + 质心），优先用它的值：

- 语义由作者保证（单位、参考点、是否含物理子步）；
- 不受采样噪声与 tick 量化影响；
- 不依赖"上一次采样"，因此**第一次过门也能继承**（差分的天然盲区，见 5.1）。

代价是必须等真实 API。`frame/SubLevelVelocitySource` 就是给它的槽位：
实现返回 `Optional.empty()` 表示"取不到"，上层按 ZERO 处理，与"根本没装 Sable"行为一致。

### 2.3 两条路的组合顺序

```
Sable 有速度  → 用它
Sable 无速度  → 用 PoseDiffVelocityTracker（若该子层级已被采样至少两次）
都没有        → FrameVelocity.ZERO（现状，保持向后兼容）
```

这个优先级不写在骨架里，而是留给接线方：骨架只提供"差分"这一个可替换的实现，
接成一个 `SubLevelVelocitySource` 即可与 Sable 的版本互换。

### 2.4 旋转差必须用四元数相对旋转，不能分量相减

```java
// 错：分量相减
double wx = q2.x - q1.x; // ...

// 对：世界系相对旋转 Δq = q₂ ⊗ q₁⁻¹，再取轴角
Quaterniond delta = new Quaterniond(q2).mul(new Quaterniond(q1).conjugate());
```

三个具体理由：

1. **q 与 -q 是同一个姿态**。分量相减时，一次符号翻转会让"没动"变成差出 `2q` 的假旋转，
   角速度瞬间爆表（`2·acos(w)` 逼近 2π）。
2. **非线性**。分量差不正比于角速度：绕单轴旋转 θ 时 `sin(θ/2)` 才是分量，θ 大时误差不可忽略；
   轴角必须由 `w` 反解，不能线性化。
3. **多轴与顺序**。`q₂ - q₁` 没有"旋转"的含义，两个不同轴的旋转相减得不到任何一个轴。

顺序也必须写对：`Δq = q₂ ⊗ q₁⁻¹` 是**世界系**下的相对旋转（本 mod 的 Pose 约定是"局部 → 世界"）；
`q₁⁻¹ ⊗ q₂` 得到的是**体坐标系**下的同一个旋转，两者轴向不同，混用会让角速度指向错误方向，
且这个错误只在门不在旋转中心时暴露（船体中心附近的测试会全部通过）。

反解轴角：

```
θ    = 2·acos(clamp(w, -1, 1))       // 先把 Δq 归一化
axis = (x, y, z) / sin(θ/2)
ω    = axis · θ / dt
```

若 `w < 0`，先取 `-Δq`（同一个姿态、相反的符号），得到 θ ∈ [0, π] 的最短弧——
否则一条 179° 的旋转会被解释成 181°，方向相反。`sin(θ/2) ≈ 0` 时（θ≈0）角速度按 0 处理，
不要拿浮点噪声当轴。

---

## 3. 建议接口：`frame/SubLevelVelocitySource`

```java
@FunctionalInterface
public interface SubLevelVelocitySource {
    SubLevelVelocitySource NONE = id -> Optional.empty();

    Optional<FrameVelocity> velocityOf(UUID subLevelId);
}
```

约定（完整版见源文件 javadoc）：

- **`Optional.empty()` 的语义是"零速度"，不是"失败"。** 调用方无分支地写成
  `source.velocityOf(id).orElse(FrameVelocity.ZERO)`；不要用异常表达"不知道"，
  否则一次取不到速度就会把服务端 tick 带崩。
- 必须 null-safe（`subLevelId == null` → empty），因为 id 来自存档与网络 payload。
- 必须无副作用：不做同步区块加载、不碰 GL、不触发其他 mod 的静态初始化。
- 可能被服务端主线程调用；实现方自己负责线程安全（`Pose` 与 `FrameVelocity` 构造时已做防御性拷贝）。
- 调用频度是"每 tick 每端点一次"，实现内部应缓存反射查找结果。

---

## 4. 实现骨架：`frame/PoseDiffVelocityTracker`

**纯类**：只依赖 `Pose`、`FrameVelocity` 与 JOML，不 import 任何 Minecraft 类型，因此可以在纯 JUnit 里
用具体数值断言（见 `src/test/java/com/aeroportal/frame/PoseDiffVelocityTrackerTest.java`）。

```java
public FrameVelocity observe(UUID id, Pose pose, long tick); // 采样一次，返回该 id 的速度场
public void forget(UUID id);                                 // 丢弃某 id 的历史（实体离开/传送完成）
public void prune(int maxEntries);                           // 设定容量上限并立即裁剪（0 = 清空）
```

实现要点：

- 内部 `LinkedHashMap<UUID, Sample>`（`Sample = pose + tick`），每次 `observe` 先 `remove` 再 `put`，
  于是**迭代顺序即"最近采样顺序"**，`prune` 从头部淘汰 → LRU 语义，无需额外计数器。
- `center` 取**本次采样的 `position`**。这不是随手选的：`linear` 是 `p₂` 这一点的世界速度，
  而刚体速度场是 `v(p) = v(p_center) + ω × (p - p_center)`，所以以 `p₂` 为 `center` 时
  `FrameVelocity.at(p₂) == linear` 恰好成立（测试锁死）。若 Sable 的位姿原点不是它自己的速度参考点，
  应当改用 Sable 的速度，而不是给差分结果硬塞一个偏移。
- 默认容量 256（每 tick 采样的 id 数量级是"几条船"，256 足够；上限存在的意义是防止
  存档里的陈旧 UUID 无界累积）。`observe` 内部会自动裁剪，`prune` 只是显式控制。
- 非有限值（NaN/Inf）一律降级为 `FrameVelocity.ZERO`：非单位四元数、退化到零长度的四元数、
  损坏的位姿都可能出现在真实数据里，宁可这一 tick 不继承速度。

---

## 5. 行为约定

| # | 情形 | 返回 | 理由 |
| --- | --- | --- | --- |
| 5.1 | 首次 `observe`（该 id 无历史） | ZERO | 没有参照，任何猜测都是错的。代价：船刚被采样后的第一次过门不继承速度——这也是优先用 Sable 直供速度的理由之一 |
| 5.2 | `dt == 0` 或 `dt < 0` | ZERO，**且不覆盖基准样本** | 重复/乱序采样（多线程、传送后立即重采样）不应污染基准；否则一次旧 tick 会把基准打回过去，下一次算出巨大 dt |
| 5.3 | 姿态完全相同 | ZERO（线速度与角速度都是 0） | 静止是常态，必须精确为 0 而不是 1e-17 的噪声 |
| 5.4 | 纯旋转 | 线速度 0，角速度 = 轴 · θ / dt | 见 2.4；`w < 0` 取最短弧 |
| 5.5 | 纯平移 | 角速度 0，线速度 = Δp / dt，`center = p₂` | `at(p₂) == linear` |
| 5.6 | `id == null` 或 `pose == null` | ZERO | 调用方可能从损坏数据里拿到 null；不在热路径上抛 NPE |
| 5.7 | 非有限四元数/位置 | ZERO | 见 4 |
| 5.8 | 单位 | **由调用方保证一致**：`tick` 是调用方计数器，`dt` 是它的差；返回的线速度是"每 tick 格"、角速度是"每 tick 弧度" | 类里不做单位换算，也不假设 20 TPS——一旦假设了，改 tick 率的整合包就会静默错 2 倍 |
| 5.9 | 线程 | 单线程使用（服务端 tick）；客户端渲染线程必须用**另一个实例** | 无锁设计，跨线程共享会读到半更新状态 |

关于 5.8 再补一句：`FrameVelocity` 本身不带单位，`PortalTransform#mapVelocity` 只做加减与旋转，
所以"格/tick"还是"格/秒"不影响映射的正确性，只影响**与 `entity.getDeltaMovement()` 对接的那一步**——
而原版的 `deltaMovement` 就是"每 tick 格"，所以接线时用 tick 为单位最省事，不需要乘 20。

---

## 6. 接线（下一步，本文不改）

### 6.1 需要主代理改的那一行

`teleport/PortalTeleportService.java` 的 `teleport(...)` 里：

```java
// 现状
Vector3d newVel = PortalTransform.mapVelocity(src, dst, pos,
        new Vector3d(delta.x, delta.y, delta.z), FrameVelocity.ZERO, FrameVelocity.ZERO);

// 目标
Vector3d newVel = PortalTransform.mapVelocity(src, dst, pos,
        new Vector3d(delta.x, delta.y, delta.z), srcFrame, dstFrame);
```

`srcFrame` / `dstFrame` 由两个端点的 `FrameSpace` 解析：

```java
static FrameVelocity frameOf(SubLevelVelocitySource source, FrameSpace space) {
    return space instanceof FrameSpace.SubLevel sub
            ? source.velocityOf(sub.id()).orElse(FrameVelocity.ZERO)
            : FrameVelocity.ZERO;   // 世界坐标系永远不动
}
```

**注意签名**：`teleport` 目前只收到 `PortalGeometry src, dst`，拿不到 `FrameSpace`。
需要把 `link.a().space()` / `link.b().space()`（或整个 `PortalLink`）传进去——
调用点在 `handleSide` 里，`link` 就在手上，改动面只有这一个方法的参数表与它的两处调用。
`src` 对应 `sideA ? link.a() : link.b()`，`dst` 对应另一侧，**不要写反**：源侧速度要减、目标侧速度要加，
写反的表现是"过门后速度翻倍"或"过门后完全静止"。

### 6.2 采样必须在同一 tick、且在 `handleSide` 之前

```java
// onServerTick(ServerTickEvent.Post) 里，循环 links 之前
for (PortalLink link : links.all()) {
    sampleFrame(link.a().space());
    sampleFrame(link.b().space());
}
```

理由：`handleSide` 用"上一 tick 与本 tick 的世界位置"判定穿越，速度也必须来自同一对样本，
否则落点速度对应的是穿越之前的船速。同一个 id 每 tick 只采样一次（重复采样命中 5.2，返回 ZERO 且不覆盖）。

### 6.3 传送后要 `forget`

同维度分支已经有"立刻刷新采样"的逻辑（避免下一 tick 的线段横跨两扇门），那是**实体位置**的采样，
与本类的**参考系**采样无关，不要混。本类要清的是"实体离开该参考系"这件事——如果实体 id 不是参考系 id
（通常不是），则不需要 `forget`；`forget` 的用途是船被销毁/子层级卸载时回收条目。

### 6.4 建议的默认实现选择

```java
// AeroPortals 初始化时
SubLevelVelocitySource velocities = SableCompat.isAvailable()
        ? new SableVelocitySource(tracker)   // 有速度直供就用直供，退化为差分
        : new PoseDiffVelocityTrackerSource(tracker);
```

两者都可以基于 `PoseDiffVelocityTracker` 写成适配器：`id -> Optional.of(tracker.observe(id, pose, tick))`
需要"取到 pose 才能采样"，所以适配器要拿到 `SubLevelPoseSource`。这也是为什么本类**不**自己调
`SableCompat`：采样源与差分算法解耦，才能在纯 JUnit 里测算法。

---

## 7. 未验证与风险

1. **未编译、未跑测试。** 本机不执行 Gradle（构建在远程机），本文与两个新类只做了回读校验。
   新增测试的期望值是按公式手算的，第一次真跑可能因浮点容差（`1e-12`）需要放宽。
2. **差分不是真速度。** Sable 若做物理子步，tick 采样得到的是子步末值，等效于"每 tick 平均速度"；
   加速中的船会有 ≤ 1 tick 的相位滞后。这是路线 A 的固有代价，不是实现缺陷。
3. **速度继承是必要条件，不是充分条件。** 过门后玩家还必须被目标侧子层级"携带"（每 tick 跟着甲板走），
   否则下一 tick 就不会被船带着动。那属于 Sable 的实体挂载职责，本 mod 不做重新挂载，
   因此**即使速度继承正确，缺少挂载时仍会看到玩家站在甲板上被落下**。这一点必须在真机上单独确认，
   不要用"速度对了"当作船载传送已经跑通的证据。
4. **`FrameVelocity` 的 `center` 语义只在门附近有意义。** `at(p)` 用的是实体位置，门离旋转中心很远时
   （比如长条形船的两端），差分出的 ω 误差被 r 放大；这是角速度必须来自 Sable 直供的另一条理由。
5. **本文不解决穿越判定的参考系问题**（SABLE-INTEGRATION 问题 6）：判定仍用世界坐标线段。
   船速高时假阳性/假阴性会先于速度问题暴露，两者要一起验收。
