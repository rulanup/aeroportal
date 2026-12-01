# Sable 子层级接入（已实现）

> **结论：接入已完成，不再有任何推测成分。** 用的是 Sable 官方兼容库 **sable-companion**，
> 以 jarJar 形式打进本 mod 的 jar，对着真实签名编译。本文描述的是**现在代码里已经存在的行为**，
> 不是方案评估。唯一没有做的是「真实装 Sable 的端到端验收」（见第 6 节）。

| 项 | 值 |
|---|---|
| Maven 仓库 | `https://maven.ryanhcode.dev/releases` |
| 坐标 | `dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0` |
| 打包方式 | `jarJar(api(...))`，产物内路径 `META-INF/jarjar/sable-companion-common-1.21.1-1.6.0.jar` |
| 声明位置 | `build.gradle`（`repositories` 里用 `exclusiveContent` 只放行这一个 group） |
| 目标平台 | Minecraft 1.21.1 / NeoForge 21.1.249 / Java 21 |
| 主要代码 | `compat/SableCompat`、`portal/Pose`、`frame/PoseDiffVelocityTracker`、`block/PortalFrameBlock`、`portal/PortalCrossingDetector`、`teleport/PortalTeleportService` |

## 0. 为什么是 sable-companion 而不是反射

早期没有 API 文档，只能靠 `Class.forName` 猜类名，猜不到就永久降级——那条路的失败模式是
「读到合法但语义错误的数字」，代码不报错、单测也绿，只在整合包里表现为门是歪的。

sable-companion 是 Sable 作者提供的官方兼容层，**自带全部方法的「安全默认实现」，装了 Sable 时由 Sable 覆盖**。
于是可以直接对着真实签名编译，不需要猜；而没装 Sable 时它只是一个轻量 jar，不会因为缺少 Sable 就装不上。
这正是当初否决「编译期硬依赖 Sable 本体」的理由被消除的地方。

仓库声明用了 `exclusiveContent` + `includeGroup("dev.ryanhcode.sable-companion")`：
只给这一个 group 开信任，不给整个 maven 站点开信任，也不让别的依赖解析绕进这个站点。

## 1. 真实 API 清单

下面每一项都在本仓库有实际调用点，不是从文档抄来的清单。

### 1.1 入口

| 成员 | 作用 | 本仓库怎么用 |
|---|---|---|
| `SableCompanion.INSTANCE` | ServiceLoader 单例，所有查询的入口 | `SableCompat` 里唯一触碰 Sable 的地方；**只在确认 Sable 在场之后**才读它 |

### 1.2 `SubLevelAccess`（一个子层级 = 一艘船）

| 方法 | 作用 | 本仓库怎么用 |
|---|---|---|
| `logicalPose()` | 该子层级的**权威姿态**（服务端语义） | 换算成 `Pose`（姿态解析）与 `transformPositionInverse`（plot 坐标 → 局部坐标） |
| `lastPose()` | 上一帧/上一次的姿态快照 | **本仓库不使用**：差分用的是我们自己在 tick 上采到的样本，见 `PoseDiffVelocityTracker` |
| `getUniqueId()` | 子层级 UUID，跨维度、跨会话稳定的标识 | 建索引的键；`PortalEndpoint` 持久化与网络同步的就是它 |
| `boundingBox()` | 该子层级的包围盒 | **本仓库不使用**（枚举用的是整世界包围盒，见 2.1） |
| `getName()` | 人类可读名字 | **本仓库不使用**（日志只用 UUID 与索引大小） |

### 1.3 `Pose3dc`（Sable 的姿态值对象）

| 方法 | 作用 | 本仓库怎么用 |
|---|---|---|
| `position()` | 姿态的位置分量（Sable 公式里的 `pos`） | 传给 `Pose.fromRotatedAbout` |
| `orientation()` | 旋转（四元数） | 同上 |
| `rotationPoint()` | **旋转支点**，Sable 是绕它旋转的 | 同上——这是两者公式不同之处，见 2.2 |
| `scale()` | 缩放 | **本仓库不使用**：`Pose` 只建模刚体，带缩放的载具不在支持范围 |
| `transformPosition(...)` | 局部点 → 世界点 | **本仓库不使用**：等价功能由 `Pose#transform` 提供，且要能纯 JUnit 测 |
| `transformPositionInverse(...)` | 世界点 → 局部点 | `SableCompat#toSubLevelLocal`：把玩家点出来的 plot 坐标换算成门在该子层级里的局部坐标 |
| `transformNormal(...)` | 方向向量变换（只转不平移） | **本仓库不使用**：门的轴向量由 `Pose#rotate` 变换 |

### 1.4 查询入口（注意：**没有**按 UUID 查子层级的方法）

| 方法 | 作用 | 本仓库怎么用 |
|---|---|---|
| `getContaining(level, position)` | 给定世界坐标，返回包含它的子层级 | `SableCompat#subLevelAt`：建门时判断这块方块属不属于某条船 |
| `getAllIntersecting(level, boundingBox)` | 给定世界包围盒，返回与之相交的全部子层级 | `SableCompat#refresh`：每 tick 整份枚举，建立 UUID → 子层级 的索引 |

## 2. 关键设计决定与理由

### 2.1 没有按 UUID 查子层级的入口 → 只能整份枚举 + 按 tick 缓存

本 mod 的模型以 **UUID 为键**：门对要跨维度、跨会话持久化，存档里只能放 UUID，
不可能放一个运行时对象引用。但 Sable 只提供「按位置查」（`getContaining`）与
「按包围盒查」（`getAllIntersecting`），**没有「按 UUID 查」**。

于是 `SableCompat#refresh` 每 tick 用**覆盖整个世界的包围盒**枚举一次全部子层级，
建出 `Map<UUID, SubLevelAccess>`。子层级数量是个位数量级（几条船），一次枚举的成本可以忽略，
因此按 tick 缓存而不是每帧每门各查一次。

刷新点有两处，因为两侧的时钟不同：

- **服务端**：`AeroPortals#onServerTick`（`ServerTickEvent.Post`）用主世界与 `getTickCount()` 刷新；
- **客户端**：`PortalRenderHook#onRenderLevel` 借渲染帧刷新，用 `level.getGameTime()` 去重。

两侧都用 gameTime/tickCount 去重，所以「每帧调用」实际只是每 tick 一次比较。
**已知性能风险见第 6 节**——这是当前实现里唯一一处明显不划算的开销。

### 2.2 姿态换算：rotationPoint 必须折进平移量

两边的变换公式不一样，这一步不能省：

- 我们的 `Pose`：`p' = R·p + position`
- Sable 的 `Pose3dc`：`p' = pos + R·(p − rp) + rp`（绕 `rotationPoint` 旋转）

两者等价的充要条件是：

```
position = pos + rp − R·rp
```

实现是 `Pose.fromRotatedAbout(position, rotation, rotationPoint)`。**为什么不能直接取 `position()`**：
多数载具的 `rotationPoint` 是零，此时两种写法结果完全一样，手工验证看不出差别；
但绕非原点自转的载具会整体错位，而这个错误在静态测试里完全看不出来。
`PoseSableConversionTest` 用 Sable 的原始公式作为**独立参照实现**，对六个点逐个断言，
其中 `nonZeroPivotIsFoldedIntoTheTranslation` 是唯一能抓到「漏掉 −R·rp 这一项」的用例。

换算刻意放在 `Pose`（纯数学、无 Minecraft 类型）而不是 `SableCompat` 里：
`Pose3dc` 是接口，测试环境拿不到实现，只有把公式搬到纯类里才能用具体数值钉死。

### 2.3 建门：plot 坐标必须换算成子层级局部坐标

Sable 把子层级的方块放在 **plot 网格的极远坐标**里。玩家在船上点出来的 `BlockPos` 就是 plot 坐标
（百万量级），它**不是**门在船上的位置。

`PortalEndpoint` 对子层级端点存的是**局部原点**，由 `resolve()` 用姿态变换回世界。
若把 plot 坐标直接存进 `localOrigin`，得到的就是「局部坐标是几百万」的荒谬值——传送和渲染都会当场崩。

所以 `PortalFrameBlock.Door#endpoint(ServerLevel)` 的流程是：

1. `SableCompat.subLevelAt(level, origin)` 问这个位置属不属于某个子层级；
2. 属于 → `SableCompat.toSubLevelLocal(uuid, origin)` 用 `logicalPose().transformPositionInverse`
   把 plot 坐标换算成局部坐标，存 `PortalEndpoint.onSubLevel(uuid, 局部原点, ...)`；
3. 不属于，或第 2 步拿不到姿态 → 退回 `PortalEndpoint.world(origin, ...)`。

第 3 步的取舍是刻意的：**宁可按世界门建，也不要在建门这一步失败**——玩家的两个角点已经选完了，
此时报错只会让他重新选一遍。按世界门建的位置是 plot 坐标，至少在坐标上是自洽的。

> 实现注记：`transformPositionInverse` 返回 Minecraft 的 `Vec3`，而 JOML 没有
> `Vector3d(Vec3)` 构造器，必须逐分量构造。这是一个编译期就能发现、但看签名容易写错的地方。

### 2.4 无 Sable 时的守卫方式

`SableCompat#isAvailable()` 用 `ModList.get().isLoaded("sable")` 判断，**不是**判断 companion 类是否存在——
companion 作为 jarJar 依赖永远在场，它存在与否和「Sable 装没装」是两件事。

**这条守卫是硬性的**：`SableCompanion.INSTANCE` 是 ServiceLoader 单例，
在没有实现时触碰它会抛异常。所以 `isAvailable()` 为 false 时**绝不**读 `INSTANCE`，
`refresh` 直接清空索引返回，`poseOfSubLevel` / `subLevelAt` / `toSubLevelLocal` / `velocityOfSubLevel`
全部返回 empty。所有入口外面还套了 `catch (Throwable)`：兼容层不许因为另一个 mod 的类加载问题把主 mod 带崩。

失败一律降级为「不在场」，上层不需要为依赖是否在场写分支：
`PortalEndpoint#resolve` 与 `PortalCrossingDetector` 对 empty 的处理都是 `orElse(Pose.IDENTITY)`。

## 3. 数据流（按代码实际顺序）

```
建门（服务端）
  PortalFrameBlock#deriveDoor        角点 → 世界几何（内腔矩形、法向朝玩家所站一侧）
  Door#endpoint(ServerLevel)         问 Sable：这块方块属于哪个子层级？
      ├─ 属于 → toSubLevelLocal     → PortalEndpoint.onSubLevel(uuid, 局部原点, 轴, 尺寸)
      └─ 不属于/拿不到 → PortalEndpoint.world(plot 坐标, 轴, 尺寸)
  PortalLinkManager#create           写 PortalSavedData（UUID 为键）
  AeroPortalsNetwork.syncTo(player)  全量下发

存档与网络同步
  PortalSavedData                     NBT：space="sublevel" + subLevelId(UUID) + 局部原点 + 两轴 + 尺寸
  PortalLinkSyncPayload               ByteBuf：同上（boolean + 两个 long + 9 个 double）
  单条损坏的存档记录只跳过并记日志，不拖垮整表

渲染解析（客户端，每帧）
  PortalRenderHook#onRenderLevel
      SableCompat.refresh(minecraft.level, gameTime)   每 tick 一次枚举
      PortalFrameProvider frames = manager.frameProvider()   ← WorldFrameProvider
      link.a().resolve(frames)                          Pose.transform/rotate 折成世界几何
      （provider 未初始化时退回恒等，与世界门行为一致）

传送解析（服务端，每 tick）
  PortalTeleportService#onServerTick → handleSide
      geometry = endpoint.resolve(frameProvider)        当前 tick 的世界几何
      currentFrame = frameProvider.poseOf(space)        当前姿态；lastFrame 存上一 tick 的姿态
      PortalCrossingDetector.detect(endpoint, frames, previousFrame, previousWorld, currentWorld)
          → 两个采样点各用自己那一 tick 的姿态投影回局部，在局部坐标里求交
      teleport(...) → PortalTransform.mapPosition / mapVelocity / rotateDirection

速度
  SableCompat.refresh 里对每个枚举到的子层级做一次
      VELOCITY.observe(uuid, toPose(logicalPose()), gameTime)
  传送时 PortalTeleportService#frameVelocity(space)
      → SableCompat.velocityOfSubLevel(uuid).orElse(FrameVelocity.ZERO)
      → PortalTransform.mapVelocity(src, dst, p, v, srcFrame, dstFrame)
```

几个容易看漏的点：

- **世界门与船载门走的是同一套入口**。`FrameSpace.World` 的解析结果是 `Pose.IDENTITY`，
  所以世界门的行为与引入姿态之前逐位相同——`PortalCrossingDetector` 甚至直接转调旧的
  `detect(PortalGeometry, ...)`，不走局部坐标路径。
- **上一 tick 姿态按「门 + 哪一侧」存**（`FrameKey(linkId, sideA)`），不是按 `FrameSpace` 存：
  同一条船上的两扇门共用同一个 space，同一 tick 内处理第二条时会读到刚写进去的当前姿态，
  差分退化成零而丢掉判定。
- **采样与判定在同一个 tick**：`handleSide` 用「上一 tick 与本 tick 的世界位置」判定，
  速度也必须来自同一对样本，否则落点速度对应的是穿越之前的船速。

## 4. 穿越判定为什么必须在门的参考系里做

这条是接入姿态之后才暴露的判定缺陷，现在已实现（`PortalCrossingDetector`）。

实体的世界位移 = 「实体相对门的位移」+「门自身的位移」。拿世界线段去和门的**当前**世界矩形求交，
量到的就不是相对运动：

- **假阳性**：实体在甲板上没动，门沿法向朝它平移了 3 格。上一 tick 的世界点落在平面负侧、
  当前世界点落在正侧 → 判为穿门，凭空传送；
- **假阴性**：实体相对门确实穿过了门面，而门同向平移 → 两点同侧，该传却不传。

解法是把两个采样点各自投影回「门在那一 tick 的参考系」：

```
q_k = R_k⁻¹ · (w_k − t_k)
```

在门的参考系里门永远是静止的，局部坐标的变化量恰好就是「实体相对门怎么动」。
判定成立后落点再用**当前**帧变换回世界（上层只认世界坐标）。

**每个采样点必须用它自己那一 tick 的姿态。** 若两个点都用当前姿态，得到的是
`R₁⁻¹·(w₀ − t₁)`，门的位移 `t₀ − t₁` 仍留在差里，假阳性一点没消除。
具体数字：门局部原点 (0,0,0)、法向 +Z，实体相对门固定在局部 (1,1,1)，
上一 tick 帧原点 (0,0,−3)、当前帧原点 (0,0,0)。正确做法得到 (1,1,1) → (1,1,1)，退化线段，不判跨越；
只用当前姿态则得到 (1,1,−2) → (1,1,1)，跨过 d=0——正是要消灭的那次假阳性。
`CrossingLocalFrameTest` 里 `usingOnlyTheCurrentPoseWouldStillReportTheFalsePositive` 把这条钉住。

代价是调用方必须同时给出上一 tick 与当前 tick 的姿态，所以 `PortalCrossingDetector`
**刻意不提供「只给当前姿态」的重载**——那条路能编译能跑，但门的位移不会被扣掉。

## 5. 降级与失效

| 情形 | 行为 |
|---|---|
| 没装 Sable | 索引为空；所有子层级端点按恒等姿态解析。船载门不跟着船动，但不崩、不报错 |
| 索引里查不到该 UUID（船刚出现、已卸载、被拆） | `poseOfSubLevel` 返回 empty → 恒等姿态 |
| 枚举本身抛异常 | 整份索引清空，当作「这一 tick 不知道任何子层级」 |
| 速度取不到（首帧、刚出现、Sable 不在场） | `orElse(FrameVelocity.ZERO)`，调用方不需要分支 |
| 建门时拿不到姿态 | 退回世界坐标端点，建门不失败 |

**没有做的**：子层级生命周期处理。船被拆/合并/卸载时，索引查不到 → 姿态退化成恒等，
门会跳到世界原点附近（而不是「停在最后一帧姿态」）。这是一个已知的、产品层面的降级选择，
不是遗漏——两套策略（「门留在原地」还是「门没了」）都需要真机观察才能定，目前选了与现有
`orElse(Pose.IDENTITY)` 一致的那一种。

## 6. 未验证项（这是本文最该先读的一节）

1. **真实 Sable 环境下的端到端完全没有验证过。** 具体地说，下面这条链一次都没在装有
   Sable / Create Aeronautics 的环境里跑过：建船 → 在船上建门 → 开船 → 门跟着船动 → 过门 → 速度继承。
   已经验证的只是「接线与数学」：`PoseSableConversionTest`（换算公式对独立参照）、
   `SableCompatTest`（无 Sable 时安静降级）、`CrossingLocalFrameTest`（局部坐标判定的假阳性被消除）、
   `PoseDiffVelocityTrackerTest`（差分行为）、`SubLevelEndpointResolveTest`（子层级端点 `resolve` 成世界几何：
   平移跟随、旋转、缺姿态降级）、以及既有 GameTest（6 个 `@GameTest`，全部是静态门，
   `gametest` 包里没有任何 `FrameSpace` / 子层级引用）。这些**都不能**代替真机验收。
   注意：本轮只改文档，**没有运行构建或测试**，上述测试是否全绿以 CI 为准。
2. **性能：每 tick 用整个世界包围盒枚举子层级。** `SableCompat#refresh` 的
   `EVERYTHING` 包围盒是 `(-3e7, -1e5, -3e7) ~ (3e7, 1e5, 3e7)`，服务端每 tick 一次、
   客户端每渲染帧一次（内部按 gameTime 去重）。当前判断是「子层级数量是个位数，成本可忽略」，
   但**这个判断没有实测数据支撑**：如果 Sable 的 `getAllIntersecting` 内部要遍历全部 plot/子层级
   或做空间查询，这个调用会随船上数量线性增长，而它发生在每个 tick 的最前面。
   若要收紧，第一选择是把包围盒换成「已加载区块的并集」或让 Sable 提供一个可按维度查询的入口，
   而不是简单地降低刷新频率（姿态过期会让门停在上一秒的位置）。
3. **`logicalPose()` 与渲染插值的关系没有验证。** 渲染侧现在直接读 tick 姿态，
   而船模型本身通常按 partialTick 插值渲染。若 Sable 的 `logicalPose()` 不含插值，
   高速船上会看到「门框相对甲板每 tick 抖一下」。这一点只能在真实客户端上看。
4. **`scale()` 未建模。** `Pose` 只建模刚体，带缩放的子层级（若 Sable 允许）会让门整体错位。
5. **首次过门不继承速度。** 差分的固有盲区：某个子层级刚被采样一次时没有参照，速度是零。
   等 Sable 提供直供速度后应优先改用它。

## 7. 相关代码索引

| 文件 | 职责 |
|---|---|
| `compat/SableCompat` | 唯一的 Sable 接触点：在场判断、索引刷新、姿态查询、plot→局部换算、速度查询 |
| `portal/Pose` | 刚体姿态（`p' = R·p + position`）；`fromRotatedAbout` 是 Sable 公式的换算 |
| `portal/FrameSpace` / `PortalEndpoint` | 端点所在坐标系（World / SubLevel）与局部几何、NBT 编解码 |
| `frame/WorldFrameProvider` | `PortalFrameProvider` 的唯一实现：世界恒等，子层级转给 `SableCompat` |
| `frame/PoseDiffVelocityTracker` | 由姿态差分求速度场（纯类，可纯 JUnit 测）；细节见 [FRAME-VELOCITY.md](FRAME-VELOCITY.md) |
| `portal/PortalCrossingDetector` | 局部参考系下的穿越判定 |
| `teleport/PortalTeleportService` | 每 tick 判定、传送、速度映射、姿态快照（`FrameKey`） |
| `block/PortalFrameBlock` | 建门入口；`Door#endpoint(ServerLevel)` 决定存世界坐标还是子层级局部坐标 |
