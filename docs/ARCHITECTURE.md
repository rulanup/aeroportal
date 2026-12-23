# 架构说明

> **版本提示**　下文保留早期高度场方案和演进记录。当前跨维视图由目的地区块快照、独立地形网格、远端实体与目标光照共同绘制。同维视图按客户端渲染后端选择区段列表。当前调用链、门面裁剪、资源释放和适配版本见 [Sodium 客户端渲染](SODIUM.md)。

本文说明 Aero Portals 的三层结构、关键类职责，以及几个**看起来奇怪但其实有原因**的设计决策。
"为什么"部分只写有证据的：要么有单测钉死，要么踩过坑之后才变成现在这样（对应 [PITFALLS.md](PITFALLS.md)）。

## 1. 三层与依赖方向

```
┌─────────────────────────────────────────────┐
│ client   渲染 / 缓存 / 冒烟 harness          │  可以读 portal、net
├─────────────────────────────────────────────┤
│ net      payload 定义与注册                  │  只承载数据
├─────────────────────────────────────────────┤
│ server   teleport / data / frame            │  可以读 portal
├─────────────────────────────────────────────┤
│ portal   纯数学（JOML）                      │  不 import 上层任何东西
└─────────────────────────────────────────────┘
```

硬约束：`com.aeroportal.portal` 不出现 `net.minecraft.client.*`。这样变换数学能在
`./gradlew test` 里跑，不需要启动客户端、不需要显示环境。唯一的例外是
`PortalEndpoint` / `PortalLink` 的序列化用到 `CompoundTag` —— 那是数据格式，不是渲染依赖。

## 2. 纯数学层

这一层决定"过门之后东西在哪、朝哪、多快"，全部是 JOML 上的纯函数。

| 类 | 职责 |
|---|---|
| `PortalGeometry` | 门一侧的矩形。record `(origin, axisW, axisH, width, height)`，局部坐标 `(u, v, d)`：`u` 沿 `axisW`、`v` 沿 `axisH`、`d` 是沿法向的有符号距离。构造时校验归一化/正交/正尺寸并做防御性拷贝 |
| `PortalTransform` | 两侧之间的刚体变换：`mapPosition`、`rotationBetween`、`rotateDirection`、`mapVelocity`、`mapRotation` |
| `FrameVelocity` | 刚体速度场 `linear + angular × (p - center)`，`at(p)` 求某点世界速度 |
| `Pose` | 不可变的 position + rotation |
| `FrameSpace` | sealed：`World` 或 `SubLevel(uuid)`（飞船坐标系） |
| `PortalEndpoint` | 门的一侧 = 坐标系 + 局部原点 + 两条轴 + 尺寸；`resolve(provider)` 折成世界几何 |
| `PortalLink` | 一对门（id + 两侧 + 两个维度），v1 固定双向 |
| `PortalCrossingDetector` | 用上一位姿与本位姿的线段与门面求交判定跨越。世界门走世界坐标；子层级门把两个采样点各自投影回**它自己那一 tick** 的门参考系再求交（3.3） |
| `PoseDiffVelocityTracker` | 两次 `Pose` 采样差分出 `FrameVelocity`（线速度 + 四元数相对旋转得到的角速度）。纯类、无 Minecraft 类型，所以能用具体数值单测（3.2.3） |
| `TeleportCooldown` | 纯逻辑冷却表，挡掉过门乒乓 |
| `PortalCameraMath` | 由真实相机经门镜像出虚拟相机；相机在背面/平面上时返回 `null` |
| `RemoteTerrainMath` | B 维度坐标 → A 维度坐标，即 `PortalTransform` 的反向调用 |
| `ObliqueProjection` | Lengyel 斜近裁剪面，原地改投影矩阵第三行 |
| `PortalScreenBounds` | 把门四角投影到屏幕，得出 scissor 矩形 |

### 2.1 变换约定：为什么是 `width - u` 而不是 `u`

局部坐标映射写作 `(u, v, d) → (width - u, v, -d)`，几何上等于绕 `axisH` 转 180°
（`W → -W'`、`H → H'`、`N → -N'`）。

如果偷懒写成 `(u, v, -d)`，线性部分行列式是 **-1**，那是镜像反射而不是刚体旋转：玩家过门后
左右手互换、视角左右颠倒，而位置数值上看不出任何异常。`PortalTransformTest` 用行列式断言
把这件事锁死，改坏了会立刻红。

方向也要对上：法向取 `axisW × axisH`，规定它指向"进入侧"。这样 `signedDistance` 为正就是
站在门前、为负就是背后，跨越检测、虚拟相机取舍、斜裁剪面保留哪一侧全都复用这一个符号约定。

### 2.2 速度映射

```
v' = R_dst→src⁻¹ ( v - v_src_frame(p) ) + v_dst_frame(p')
```

顺序是先扣掉出发侧参考系速度（得到相对速度）、旋转到目标侧、再叠加目标侧参考系速度。

**两侧都必须算，这不是对称性上的讲究**：只扣不加，过门后速度会凭空少掉目标侧那一份
（表现为"船开过来接人，人过了门就慢下来"）；只加不扣，出发侧那一份会被算两遍
（表现为"从开着的船上跳进门，出去像被弹射"）。静止门（两侧 `FrameVelocity.ZERO`）时公式
退化成纯旋转，模长不变 —— GameTest 里那条"静止门速度模量守恒"钉的就是这个退化情形。

参考系速度从哪来：`PortalTeleportService#frameVelocity` 对 `FrameSpace.SubLevel` 查
`SableCompat.velocityOfSubLevel`，**取不到按零速度处理**（不是失败）；`FrameSpace.World` 恒为零。

### 2.3 首帧只采样，不判定

`PortalTeleportService` 第一次在 AABB 里看到某个实体时只记录位置，不做过门判定。
否则新生成实体会被 `(0,0,0) → 当前位置` 这条假线段判定为"穿门"，直接被拉去传送。
传送完成后立刻用新位置刷新采样，避免下一 tick 的线段横跨两扇门。

## 3. 服务端层

| 类 | 职责 |
|---|---|
| `AeroPortals` | `@Mod` 入口。注册 COMMON 配置；`ServerStartedEvent` 里建 `PortalLinkManager` 与 `PortalTeleportService`；登录时同步门列表（冒烟环境顺带建门） |
| `PortalLinkManager` | 门对索引（`create` / `get` / `all` / `remove`），存储委托给存档 |
| `PortalSavedData` | `SavedData`，挂在主世界 `dataStorage` 上，随存档持久化 |
| `PortalTeleportService` | `ServerTickEvent.Post`：每扇门逐侧扫 AABB 内的实体，判定跨越、查冷却、执行变换 |
| `WorldFrameProvider` | `PortalFrameProvider` 的唯一实现：世界坐标系返回恒等姿态，子层级转调 `compat/SableCompat#poseOfSubLevel`（拿不到就返回 empty，调用方按恒等降级） |
| `compat/SableCompat` | Sable 子层级的**真实接入层**：编译期依赖官方 `sable-companion`，按 tick 缓存 `UUID → SubLevelAccess` 索引，提供姿态、速度、建门时的坐标换算（见 3.2） |
| `block/PortalFrameBlock` | 门框方块：连接器右键采集两个对角角点 → 校验竖直矩形 → 建 `PortalLink`；选点状态读写自手持 `ItemStack` 的数据组件 |
| `registry/ModBlocks`、`ModItems`、`ModDataComponents`、`ModCreativeTabs` | 门框方块、传送门连接器（`item/PortalConnectorItem`）、选点状态的数据组件、`aeroportal:main` 创造页。自注册走 `FMLConstructModEvent` 取 mod 总线（1.21.1 的 `DeferredRegister` 只有 `register(IEventBus)`） |
| `AeroPortalsNetwork` | `RegisterPayloadHandlersEvent`（**MOD 总线**）注册网络载荷，处理链接、订阅、同步和预测。静态门不发送运动姿态包 |

传送分两条路径：

- **同维度**：`entity.teleportTo(x, y, z)` + 直接设 `deltaMovement` / `yaw` / `pitch`
  （LivingEntity 还要同步 `yHeadRot` / `yBodyRot`，否则第三人称视角会歪），然后刷新采样。

两条路径共用的前置步骤，是**移动门**（船载门）带来的：

1. 每 tick 先取该门所在参考系的当前姿态，与**上一 tick** 的姿态一起交给
   `PortalCrossingDetector`。判定必须在门自己的参考系里做（3.3）；
2. 速度映射时两侧参考系的速度**都要算**：先扣出发侧、再叠加目标侧。只扣不加等于后退，
   只加不扣等于速度翻倍；
3. 跨维度分支仍走 `changeDimension`。
- **跨维度**：先在目标位置加 `TicketType.PORTAL` 区块票（半径 3，即落点周围 7×7 区块；否则
  `changeDimension` 落地时区块可能没加载、实体直接掉进虚空），再走
  `changeDimension(DimensionTransition)`，最后丢掉采样（换维度后上一位姿没有意义）。

跨维度还有一层容易被误读的时序：`changeDimension` **不会**当场把新实体放进目标世界。它末尾走
`addDuringTeleport`，把实体放进 `PersistentEntitySectionManager` 的**待插入队列**，等目标区块进入
**entity-ticking** 才真正落位。所以"传送成功"和"查得到实体"是两个时刻：落点区块只是被 `getChunk`
拿到"已加载"时，`getEntities().get(id)` 与全表扫描都返回 0 个，看起来像传送失效，实际是实体还没进世界。
真机上上面那张 PORTAL 票据加上玩家距离就会把区块推进 ticking，产品侧不需要额外动作。测试里没有玩家，
只能自己造 ticking。**这里走过一段弯路**：先试的 `setChunkForced(..., true)` 是错的 —— 它会写
`ForcedChunksSavedData` 并落盘，把下一次运行变成热世界假绿，而且在冷世界里 200 tick 内仍不足以
让实体落位（见 PITFALLS 第 16、17 条）。**现在的做法是内存 region ticket + 先证明前提**：
`addRegionTicket(type, pos, 2, pos)` 得等级 `33 - 2 = 31`（正好是 `ChunkLevel.isEntityTicking`
的阈值），票据类型用 `TicketType.create(name, ChunkPos::toLong)`（两参重载的 timeout 为 0，
永不过期，不像 `PORTAL` 那样自带 300 tick 超时）；再在落点区块放一个探针实体，它可见 ⇔ 该区块
确实 entity-ticking，然后才建门并断言。前提不成立时用例会失败并打印 `ticketLevel` /
`tickingChunk` / `entityTickingFutureDone`，而不是挂到全局超时（见 PITFALLS 第 18 条）。
跨维度 GameTest 因此**已经恢复启用**，5 个 `@GameTest` 全部生效。

搜索范围是门四角的 AABB **外扩 2.5 格**（先 `inflate(0.5)` 补厚度、再 `inflate(2.0)` 搜索边距）；
门本身零厚度，那 0.5 格是为了避免 AABB 退化成一个平面。

传送的可观察副作用就地发出，不新增网络通道：`Level#playSound`（`SoundEvents.PORTAL_TRAVEL`）与
`ServerLevel#sendParticles`（`ParticleTypes.PORTAL`）本身就按玩家可见范围下发，再加一个 S2C 包
只会多一条要维护的路径。

### 3.1 门面矩形取门框内腔

`PortalFrameBlock` 由两个对角角点推出矩形。这里有一个必须踩一次才知道的坑：**门面不能等于门框**。

门框方块是实心的。如果 `PortalGeometry` 的矩形和门框外沿重合，实体要过门就得先穿过门框那圈实心
方块 —— 走不过去，于是 `PortalCrossingDetector` 一次都不会触发，表现为「门建出来了、也画出来了，
就是进不去」。所以宽度和高度都按 `含两端方块数 - 2` 取内腔：

```java
int width = outerWidth - 2;    // 内腔：门框实心，覆盖门框会让实体走不进去
int height = outerHeight - 2;
```

配套的校验也按外沿算（1–21 宽 / 2–21 高），否则内腔会先被减到 0。

两个刻意的取舍：

- **选点存在物品上**（`ItemStack` 的数据组件 `aeroportal:portal_connector_state`，见
  `item/PortalConnectorItem` 与 `item/PortalConnectorState`）：状态的键是**物品实例**而不是玩家，
  所以两把连接器各记各的、主副手互不干扰、玩家之间递连接器时状态跟着物品走。
  旧实现是 `Map<UUID, CornerSelection>` 静态表，要靠 `MAX_SELECTIONS = 256` 容量兜底与登出时
  `onPlayerLoggedOut` 清理才不会随登出玩家数无限增长——这两块代码在迁移后已整体删除；
- **建门失败保留已选状态**：失败原因通常是环境性的（存档写不进去、端点非法），换个时刻重试即可，
  没必要让玩家重选两个点。

**门 B 不再是"沿法向偏移 8 格"的临时值**：两扇门各带自己的维度键与几何配对，`/aeroportal settarget`
可以事后改 B 侧维度与坐标。`withOrigin` 刻意用 record 构造器而不是 `PortalEndpoint.world()`——
后者会把 B 端点从子层级坐标系里摘出来。

### 3.2 Sable 接入层：为什么现在编译期依赖，而不是反射

**早期的做法是反射**（`Class.forName(name, false, loader)` 逐个猜候选类名）。放弃它的原因是
一个很实际的问题：**反射在猜错的时候是静默的**。类名猜不到就等价于"不在场"，而"不在场"又恰好
是合法降级状态 —— 于是"API 名字变了"和"Sable 没装"在可观察行为上完全一样，只能靠人工去比对。

**现在的做法是编译期依赖官方的 `sable-companion`**：

```groovy
// build.gradle
exclusiveContent {
    forRepository { maven { url = "https://maven.ryanhcode.dev/releases" } }
    filter { includeGroup("dev.ryanhcode.sable-companion") }
}
jarJar(api('dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0'))
```

关键点是它**不是**直接依赖 Sable 本体，而是依赖 Sable 官方提供的**兼容库**：
`sable-companion` 自带全部方法的"安全默认实现"，装了 Sable 时由 Sable 覆盖，没装时就退回默认。
所以它可以在没有 Sable 的环境里正常加载，用 `jarJar` 打进产物
（`META-INF/jarjar/sable-companion-common-1.21.1-1.6.0.jar`），不需要玩家额外装什么。
`exclusiveContent` 只放行这一个 group，不给整个 maven 站点开信任。

于是 `SableCompat` 可以对着**真实签名**编译，不再有"猜类名"这一层不确定性：

| 真实 API | 用途 |
|---|---|
| `SableCompanion.INSTANCE` | ServiceLoader 单例 |
| `SubLevelAccess#logicalPose()` / `lastPose()` / `getUniqueId()` / `boundingBox()` / `getName()` | 子层级访问 |
| `Pose3dc#position()` / `orientation()` / `rotationPoint()` / `scale()` / `transformPosition()` / `transformPositionInverse()` / `transformNormal()` | 姿态与其逆变换 |

**降级行为没有变**：`isAvailable()` 仍然用 `ModList.isLoaded("sable")` 守卫 —— 不能只看 companion
类在不在，因为它作为 jarJar 依赖**永远在场**；真正要看的是 Sable 本体有没有装。而且**在 Sable
不在场时绝不能触碰 `SableCompanion.INSTANCE`**（ServiceLoader 没有实现时会抛）。其余所有入口
仍然一律吞掉 `Throwable` 并降级为"不在场"：兼容层不许因为另一个 mod 的类加载问题把主 mod 带崩。

#### 3.2.1 没有"按 UUID 查子层级"的入口

这是整个接入里最关键的一条约束。companion 只提供两个查询：

- `getContaining(level, 位置)` —— 这个位置属于哪个子层级；
- `getAllIntersecting(level, 包围盒)` —— 这个盒子与哪些子层级相交。

而我们的模型**以 UUID 为键**：门对要跨维度、跨会话持久化，端点里存的是
`FrameSpace.SubLevel(uuid)`。所以"由 UUID 取姿态"只能整份枚举一遍建索引：

```java
CACHE.clear();
for (SubLevelAccess access : SableCompanion.INSTANCE.getAllIntersecting(level, EVERYTHING)) {
    CACHE.put(access.getUniqueId(), access);
}
```

`EVERYTHING` 是覆盖整个世界的包围盒（±3e7 / ±1e5）。**按 `gameTime` 去重成每 tick 一次**，
客户端借渲染帧刷新、服务端借 `ServerTickEvent.Post` 刷新。

**这是已知的性能风险，不是已完成优化**：子层级数量是个位数（几艘船）时成本可以忽略，
但载具数量上百、或 `getAllIntersecting` 内部不是线性扫描时，这条路径会成为每 tick 的固定开销。
真要修得让上游提供按 id 查询，或者改成"按门所在区块查询 + 局部缓存"。

#### 3.2.2 姿态换算：两套公式不能混用

我们的 `Pose` 定义是 `p' = R·p + position`；Sable 的 `Pose3dc` 是
`p' = pos + R·(p - rp) + rp`，即**绕 `rotationPoint` 旋转**。两者等价的充要条件是

```
position = pos + rp - R·rp
```

多数载具的 `rotationPoint` 是零，直接取 `position()` 看不出任何问题 —— 但绕非原点自转的载具会
**整体错位**，而这个错误在静态测试里完全不可见。所以换算收敛到 `Pose.fromRotatedAbout`，
并单独有 `PoseSableConversionTest` 用 Sable 的原始公式作为独立参照逐点比对。

#### 3.2.3 速度：Sable 只给姿态，差分是唯一来源

Sable 不提供线速度/角速度，`PoseDiffVelocityTracker` 用两次姿态采样差分：

```
linear  = (p₁ - p₀) / dt
angular = axis( q₁ · q₀⁻¹ ) · angle / dt     // 相对旋转，不是分量相减
```

两个必须写对的点：

- **相对旋转必须是 `q₂ · conj(q₁)`（世界系）**，不是分量相减 —— `q` 与 `-q` 是同一姿态，
  分量相减会把"没动"变成差出 `2q` 的假旋转；也不能写成 `conj(q₁)·q₂`（体坐标系，轴向不同）。
  另外要取最短弧（`delta.w < 0` 时整体取反），否则 179° 会被解释成 181°、轴向翻转。
- **它单独缓存"最近一次算出的速度"**。原因很具体：调用方（传送服务）在一个 tick 内可能查
  多次同一个参考系，而样本已经被本次 `observe` 覆盖成当前姿态了，现算只能得到 `dt = 0`。

`dt <= 0` 返回 ZERO 且**不覆盖基准样本**：同一 tick 被重复采样时，若把基准更新到"同一个 tick"，
下一次仍有 dt 可用；但若把基准更新到"更早的 tick"（乱序），下一次就会算出巨大 dt 并得到荒谬速度。
保留旧样本的代价只是"这一次没继承速度"，远小于"速度变成天文数字"。

#### 3.2.4 建门入口：谁来产出子层级端点

这是第 19 条坑的修法。`PortalFrameBlock.Door#endpoint(ServerLevel)`：

```
问 Sable：这个位置属于哪个子层级？
├── 属于 → transformPositionInverse 换算局部坐标 → PortalEndpoint.onSubLevel(uuid, local, ...)
└── 不属于 / 拿不到姿态 → PortalEndpoint.world(origin, ...)   // 退回，不让建门失败
```

为什么必须换算：Sable 把子层级方块放在 **plot 网格的极远坐标**里，玩家点出来的 `BlockPos`
就是 plot 坐标，而 `PortalEndpoint` 对子层级存的是**局部**原点。不换算就是几百万的荒谬值
（PITFALLS 第 20 条）。

为什么拿不到姿态要退回世界坐标而不是报错：玩家已经选完两个角点，建门失败意味着他要重选四个点
（跨两个维度）。按世界门建至少"位置是 plot 坐标、不会崩"，是可以事后修的状态。

#### 3.2.5 仍然未验证的部分

`sable-companion` 的**签名**是编译期核对的（真实 API，不是反射猜的），但
**真实装 Sable 的端到端（建船 → 船上建门 → 开船过门）没有跑过** —— 它需要带 Sable 的整合包，
本仓库与 CI 都提供不了。所以以下都属于未验证：真机上姿态读数对不对、门是不是真的跟着船走、
过门时速度算得对不对、以及 3.2.1 的每 tick 枚举在真实载具数量下的开销。

### 3.3 穿越判定必须在门自己的参考系里做

船载门的门框每 tick 都在动。实体的世界位移 = 「实体相对门的位移」+「门自身的位移」，
两者混在一起时，拿**世界线段**去和门的**当前世界矩形**求交，量到的就不是相对运动：

- **假阳性**：门朝实体扫过来（实体在甲板上、相对门静止）。门沿法向平移 3 格，实体世界位置
  也跟着平移 3 格；但平面已经跑到实体前面去了，于是"上一 tick 的世界点"落在平面负侧、
  "当前世界点"落在正侧 —— 世界线段被判为穿门，**凭空传送**；
- **假阴性**：实体相对门确实穿过了门面，而门同时朝同一方向平移。世界线段两端落在平面同侧 ——
  **该传却不传**。

解法是把两个采样点各自投影回门在**那一 tick** 的参考系，在局部坐标里做线段与矩形求交。
在门的参考系里门永远静止，于是局部坐标的变化量恰好就是"实体相对门怎么动"。

#### 3.3.1 每个采样点必须用它自己那一 tick 的 pose

这是整节里最容易写错的一处。投影公式是

```
q_k = R_k⁻¹ · (w_k - t_k)
```

即**上一 tick 的世界点减去上一 tick 的帧原点**，当前 tick 的世界点减去当前 tick 的帧原点。

若图省事两个点都用当前姿态，得到的是 `R₁⁻¹·(w₀ - t₁)` —— 门的位移 `t₀ - t₁` 仍然留在差里，
**假阳性一点没消除**。具体数字（`CrossingLocalFrameTest` 里就钉着这组）：门局部原点 (0,0,0)、
法向 +Z，实体相对门固定在局部 (1,1,1)，上一 tick 帧原点 (0,0,-3)、当前帧原点 (0,0,0)。
正确做法得到 (1,1,1) → (1,1,1)，退化线段、不判跨越；两个点都用当前姿态则得到
(1,1,-2) → (1,1,1)，跨过 `d = 0` —— 正是要消灭的那次假阳性。

代价是**调用方必须同时持有上一 tick 与当前 tick 的姿态**。`PortalCrossingDetector` 刻意**不提供**
"只给当前姿态"的重载，就是为了不让那条路看起来是对的。`PortalTeleportService` 用
`Map<FrameKey, Pose> lastFrame` 记住上一 tick 的姿态，键是「哪扇门的哪一侧」而不是
`FrameSpace` —— 同一条船上的两扇门共用同一个 space，同一 tick 内处理第二条时会读到刚写进去的
当前姿态，差分退化成零而丢掉判定。

#### 3.3.2 世界门必须逐位不变

`FrameSpace.World` 的逆变换是恒等，但实现没有"用恒等姿态再算一遍"，而是**直接转调旧的
`detect(PortalGeometry, previous, current)`**：世界门根本走不到新代码。这样"世界门的行为与改动前
逐位相同"是结构保证的，不依赖"恒等姿态下数学恰好等价"。

落点换回世界时用**当前**帧而不是上一帧：门在动，"上一 tick 门在哪"已经不是"门现在在哪"，
上层（传送、粒子、音效）要的正是此刻的位置。

## 4. 客户端层

| 类 | 职责 |
|---|---|
| `PortalRenderHook` | `RenderLevelStageEvent`（`AFTER_TRANSLUCENT_BLOCKS`）：取 frame provider 把端点折成世界几何、画门框、画跨维度高度场网格、摆虚拟相机重入 `renderLevel` |
| `ClientPortalCache` | 两份门列表：`SYNCED`（服务端下发的权威数据）与 `LOCAL`（冒烟注入的测试门），`CopyOnWriteArrayList` 因为渲染线程与网络线程都读 |
| `RemoteChunkStorage` | 外来维度的原始区块 NBT，key = `dimension@chunkX,chunkZ` |
| `RemoteTerrainCache` | 外来维度的高度场（`16×16` 的 byte 数组 + 基准坐标） |
| `RemoteLevelCache` | 探针：尝试构造不挂在真实连接上的 `ClientLevel`，结果写 `lastResult` 供 harness 断言 |
| `ClientSmokeHarness` | 无头客户端冒烟：关掉阻塞界面、摆洋红塔、tick 300 断言、写标记文件 |
| `PortalDebugOverlay` | F3 叠加层：`RenderGuiLayerEvent.Post` 只认 `VanillaGuiLayers#DEBUG_OVERLAY` 这一层，在左上角画 5 行运行时计数 |

渲染入口只有一个事件，内部按顺序做这几件事：

1. 先取 frame provider，把每扇门的端点折成世界几何（`link.a().resolve(frames)` /
   `link.b().resolve(frames)`，见 4.1）；再按 `link.dimA` 过滤出本维度的门，跳过距离 > 128 格和
   贴面（`signedDistance < 0.75`）的，最多处理 `maxVisiblePortals` 扇；
2. `poseStack` 平移到相机坐标系，用 `RenderType.lines()` 画门框描边；
3. 若 `dimB` 不是当前维度，**另开一个 scissor 批次**：先按门框算出屏幕矩形并 `enableScissor`，
   再画 `RemoteTerrainCache` 的高度场线框网格（顶点经 `RemoteTerrainMath` 映回本维度），
   最后在 `finally` 里 `disableScissor`；
4. **逐扇**渲染透视：对第 1 步收集到的每扇本维度门各做一次「算 scissor → 算虚拟相机 → 换相机 →
   算斜裁剪投影 → `prepareCullFrustum` → 重入 `renderLevel` → finally 恢复」。
   `nestedRenderDepth` 作为重入守卫，默认 1 只画一层。每扇都是一次完整的重入，代价与门数成正比，
   所以扇数上限由 `maxVisiblePortals`（默认 4）控制。

第 1 步收集而不是"边遍历边渲染"的原因：门面渲染会 `endBatch` 掉自己的 `debugQuads` 批次，
跨迭代复用一个已经 build 掉的 builder 会让 `addVertex` 抛 "Not building!"。所以**每扇门都要
重新取一次消费者**，并且把"收集"与"重入渲染"分成两段。

第 3 步必须独立成批，原因是顺序：描边批次 `endBatch` 之后 scissor 才被打开，地形顶点才提交；
如果混在描边批次里画，整片线框会铺满屏幕 —— 那是「看得见但不真实」的假象，比看不见更难判断。
跨维度地形也因此天然被裁在门框矩形内：`terrainBox` 的 y 上沿与门框上沿重合，超出门口的部分
由 scissor 裁掉。

整段包在 `try/catch (Throwable)` 里，失败一次就把 `reentrancySupported` 置 false，
后续帧不再尝试 —— 渲染挂掉不该把客户端拖崩。

### 4.1 端点几何必须走 frame provider

`PortalRenderHook` 每帧向 `AeroPortals.links().frameProvider()` 取 provider，再用
`PortalEndpoint#resolve` 把端点从它所属的 `FrameSpace` 折成世界几何。取不到 provider 时退回恒等
姿态 `space -> Optional.of(Pose.IDENTITY)` —— 链接管理器在 `ServerStartedEvent` 之后才存在，而客户端
可能在更早的帧就开始渲染；恒等降级与世界坐标门的行为完全一致，所以没有回归。

这里原本写死恒等姿态。那不是"暂时简化"，而是把「门跟着船动」这条路从渲染侧彻底断掉：端点里的
`FrameSpace.SubLevel` 会被当成世界坐标，门永远钉在船出发时的位置，船开走了门还留在原地。

渲染侧还要负责**刷新 Sable 索引**：客户端没有服务端 tick，只能借渲染帧调用
`SableCompat.refresh(level, gameTime)`。它内部按 `gameTime` 去重，所以每帧调用也只是一次比较。

两点需要留意：

- `resolve` 输出的是**世界几何**，所以这里所有世界坐标判断（128 格距离、0.75 格贴面、屏幕包围盒、
  斜裁剪）都不需要为船载门再写一套；变的只是几何从哪来；
- 姿态来自 `logicalPose()`（逻辑姿态，不是渲染插值后的姿态）。**渲染帧是否要按 `partialTick`
  插值仍未验证** —— 现在的实现直接用逻辑姿态，若真机上表现为门"比船慢半拍"，那就是这里缺插值。
  这类错误的表现是整扇门错位或抖动，而不是"完全不显示"，很容易被误判成渲染管线的问题。

`frameProvider()` 里还有一个纯语言层面的坑：lambda 放进三元表达式的分支推不出唯一目标类型，
所以那里写成 `if` 分支返回（PITFALLS 第 17 条）。

## 5. 关键设计决策

### 5.1 为什么不用 stencil

1.17+ 的主 framebuffer 只保证 color + depth，**不保证 stencil 通道**。要用 stencil 就得自己建
framebuffer 或改主渲染目标的附件，接着要处理 clear、stencil op、与后处理/光影的交互 —— 成本
远高于收益。

斜近裁剪面的做法是把"门框外全部裁掉"这件事编码进**投影矩阵本身**：

- 不需要任何 GL 状态，不涉及额外缓冲；
- 是纯数学，`ObliqueProjectionTest` 三个用例分别钉住"平面内保留"、"平面外裁掉"、"退化时不动原矩阵"；
- scissor 只作为第二道限制（省 fill rate），即使算错也只影响性能，不影响正确性。

代价是裁剪面必须过门平面，相机贴近门平面时会退化 —— 所以加了"距离 < 0.75 直接跳过"的保护。

### 5.2 为什么重入 `renderLevel` 必须重算 `cullingFrustum`

`LevelRenderer.renderLevel` **不自己算视锥**。它在帧开始时由 `prepareCullFrustum(cameraPos, view, projection)`
准备好 `cullingFrustum`，之后所有区块/实体的可见性剔除都用这一个。

重入时如果什么都不做，用的是主相机的视锥：虚拟相机明明看得见的区块，按主相机判断全被判成
不可见 → **门框里只剩天空**。这个现象特别有误导性，因为它看起来像"区块没加载"，实际是"被剔除了"。

所以顺序必须是：

```
保存主相机 (cameraPos, modelView, projection)
prepareCullFrustum(虚拟相机位置, 虚拟 view, 斜裁剪 projection)
try   { renderLevel(...) }
finally { prepareCullFrustum(保存的主相机参数) }
```

`finally` 里的恢复不能省：主渲染管线后续阶段还在用这个视锥，不恢复会让主场景的剔除也错掉。

### 5.3 为什么跨维度绕开 `ClientLevel`

`ClientLevel` 的构造强依赖 `ClientPacketListener`：远端维度传 `null` 会在 `registryAccess` 上
NPE，而且就算伪造 listener，后面还有 chunk source、实体、光照、tick 一整套要养。硬啃这条
路线会把整个跨维度功能变成一个巨大的、无法分段验证的赌注。

所以把它拆成两个**可以独立验收**的部分：

1. **数据面**：`PortalChunkPayload` 用原版 `ChunkSerializer` 把目标区块序列化发过来，
   客户端存进 `RemoteChunkStorage`。这部分已经验证（25/25 区块往返）。
2. **画面**：`PortalTerrainPayload` 发 `16×16` 高度场，客户端用 `RemoteTerrainMath` 把 B 侧
   顶点映回 A 侧，画成线框网格。

线框网格没有光照和方块细节，但它把「透视几何对不对」和「客户端能不能持有第二个维度」彻底解耦：
前者已经被 7 个 JUnit 钉死（往返可逆、门面中心互映、深度镜像、列几何竖直延伸、null 安全），
后者是仍然未完成的探针。后续接 `ClientLevel` 时数据面已经就绪，只需要替换「怎么画」。

这条线的完整链路、为什么跨维度只发地形、以及 Y 对齐是怎么解决的，见第 6 节。

### 5.4 屏幕包围盒为什么自己算 view 矩阵

`RenderLevelStageEvent` 里的 model-view 矩阵**语义不保证是"世界 → 视图"**。实测直接拿它投影
门角，四个角的 `w` 全是负数，包围盒恒为空（于是每帧都走 fallback）。

所以 `PortalScreenBounds` 只用两个确定的东西：相机世界坐标 + 相机朝向，自己构造
`new Matrix4f().rotation(conj(q))`。语义清楚、可单测，也不依赖事件对象的实现细节。

### 5.5 虚拟相机为什么用 ghost `ItemEntity`

`Camera#setPosition` / `setRotation` 是 protected，`Camera#setup(level, entity, ...)` 是 public。
为了不改源码、不引 Mixin，做法是造一个只用于 setup 的 `ItemEntity`：放到虚拟相机位置、设好
yaw/pitch、`setOldPosAndRot()`，然后 `camera.setup(level, ghost, true, false, partialTick)`。
渲染完再 `camera.setup(level, player, ...)` 切回来。

### 5.6 为什么全链路用 double

Sable 位姿是双精度，远距离飞船上门的位置差 1e-3 就会让门框抖动、让斜裁剪面偏移。
所以几何、变换、速度、相机位置一律 `Vector3d` / `Quaterniond` / `Matrix3d`，
**只在提交 GL 矩阵时**降成 float。

### 5.7 事件总线

| 事件 | 总线 |
|---|---|
| `RegisterPayloadHandlersEvent` | MOD（`EventBusSubscriber.Bus.MOD`） |
| `ServerTickEvent` / `ServerStartedEvent` / `PlayerLoggedInEvent` / `RegisterCommandsEvent` | GAME（`NeoForge.EVENT_BUS`） |
| `RenderLevelStageEvent` / `ClientTickEvent` / `ScreenEvent` | GAME |

把 MOD 总线的事件挂到 GAME 上不会报错，只是**永远不会被调用** —— 表现为"包发不出去、收不到"，
没有任何日志。这是 PITFALLS 第 7 条。

## 6. 跨维度地形方案

跨维度的画面不是"在客户端持有第二个世界"，而是"把对侧地形换算回本维度再画"。这条路线是
5.3 的直接后果：`ClientLevel` 那条路无法分段验收，而地形换算的每一步都能单独钉死。

### 6.1 链路

```
服务端                                          客户端
PortalTerrainPayload(维度, baseX/baseY/baseZ, 16×16 高度偏移)
        │                                             │
        └─ handleSubscribe：surfaceYAt 采样 ──────────► RemoteTerrainCache
                                                      │
                                         RemoteTerrainMath.toSourceFrame
                                         （PortalTransform 的逆变换，B → A）
                                                      │
                                         PortalRenderHook：独立 scissor 批次
                                         → 柱子线框（lines），裁在门框矩形内
```

`RemoteTerrainMath` 是唯一知道「B 侧坐标怎么变成 A 侧坐标」的地方，7 个 JUnit 钉死往返可逆、
门面中心互映、深度镜像、列几何竖直延伸与 null 安全。渲染侧只把 `columnGeometry` 返回的柱子
顶点连成线，不参与任何坐标推导；scissor 只决定「画在哪块屏幕上」，不改任何几何。
几何错、位置错、画到框外，因此是三件能分开排查的事。

### 6.2 为什么跨维度只发地形、不发区块

`PortalChunkPayload` 送的是原版 `ChunkSerializer` 的区块 NBT，客户端存进 `RemoteChunkStorage`。
但这份数据只有在"能构造出对应维度的 `ClientLevel`"时才有消费者，而现在构造不出来（5.3）。
跨维度再发区块等于：服务端付出同步生成区块的代价（`getChunk(..., true)` 是阻塞的）、网络上
传几十个区块的 NBT，客户端收下来却没有任何一处代码会读它。

所以 `handleSubscribe` 里按 `sameDimension` 分叉：同维度照发区块（25/25 往返，有 `ClientLevel`
能真正用起来），跨维度只发 `PortalTerrainPayload`。这个分叉是代码里一条显式条件，不是"顺手
跳过" —— 将来接上跨维度 `ClientLevel` 时把条件改成恒真即可，其余不变。

### 6.3 Y 对齐：从「整片掉到门框下 16 格」到「上沿重合」

最初的症状是：地形确实提交了渲染（`terrainBox` 有值、`crossDimFrames` 在涨），但整片落在门框
下方约 16 格，画面上看不见。链路是通的，坏的只是位置。

根因是**两个 Y 来自不同时刻的两次采样**：

| 值 | 来源 | 时刻 |
|---|---|---|
| 门 B 的 Y（`origin.y`，同时被当成 `PortalTerrainPayload.baseY` 下发） | 建门时从 y=70 往下扫第一块实心方块 | 建门时，一次 |
| 高度场 `heights[i][j]` | `AeroPortalsNetwork#handleSubscribe` 里 `surfaceYAt` 再扫一遍 | 每次订阅请求 |

两次扫描之间目标区块被生成、加载过，结果就不同（下界尤其明显：先拿到基岩顶 127/128，
后一次约 40）。于是 `h - origin.y` 被夹到 −16，整片地形被压到门平面下方 16 格，而门框只有
3 格高 —— 地形整个掉出画面。

修法两条，缺一条都还会偏：

1. **高度场以中位数居中，再叠加门的竖直中心**（`round(height / 2)`）。只做「相对门 Y + 夹到 ±16」
   是不够的：若整片地形都比门低 20 格，夹完全是 −16，地形只剩一丝和门框重叠。减去中位数让地形
   跨在门平面上（一半在上、一半在下），相对高差原样保留；
2. **`baseY` 与 `heights` 同源**：`baseY` 直接取门 B 的 `origin.y`，`heights` 是相对它的偏移，
   客户端还原时不会再错位。

现在的实测结果（跨维度演示门，门框 3 格高）：

```
terrainBox = y[-63.9,-56.9]        门框 = y[-59.9,-56.9]
```

上沿 −56.9 与门框上沿重合，超出门框下沿的那 4 格由独立 scissor 批次裁掉，所以画面上看到的是
「门框里一片对侧地形」，而不是整片地形铺在门框外。

剩余限制：高度场是 `byte`，夹取范围 ±16，于是超过 16 格的相对高差会被截断（远处的山会被压平）。
要彻底解决得换 `short` 或分段下发，现在没做 —— 这是已知的精度上限，不是 bug。

## 7. 网络协议

| Payload | 方向 | 触发 | 内容 |
|---|---|---|---|
| `PortalLinkSyncPayload` | S→C | 登录 / 建门 | 全部门定义 |
| `PortalViewSubscribePayload` | C→S | 客户端订阅某扇门 | `portalId` + 区块半径 |
| `PortalChunkPayload` | S→C | 收到订阅 | 维度和区块坐标 + 原版区块 NBT |
| `PortalTerrainPayload` | S→C | 收到订阅 | 维度 + 基准坐标 + `16×16` 高度 byte 数组 |

注册用 `event.registrar("1").optional()`：`optional()` 让"对端没装这个模组"降级成不通信而不是
连接被拒，方便测试环境。

设计文档里的 `PortalStatePayload`（船载姿态同步）与 `PortalEntityPayload`（实体镜像）
**尚未实现**。注意姿态**不需要**走网络：服务端与客户端各自从本地的 `SableCompat` 索引取
（服务端借 `ServerTickEvent.Post`、客户端借渲染帧刷新），端点里存的只有 UUID 与局部坐标。

## 8. 已经接完的链路与仍然留着的缺口

**船载门这条线现在四个环节都是通的**（早期只接好了消费端，见 PITFALLS 第 19 条）：

| 环节 | 实现 | 状态 |
|---|---|---|
| 产出端点 | `PortalFrameBlock#endpoint(ServerLevel)` → `onSubLevel` + 局部坐标 | 已接 |
| 取姿态 | `SableCompat#poseOfSubLevel` ← `logicalPose()` + `Pose.fromRotatedAbout` | 已接 |
| 判跨越 | `PortalCrossingDetector` 局部坐标系，每点用各自 tick 的 pose（3.3） | 已接 |
| 算速度 | `PoseDiffVelocityTracker` 差分 → `mapVelocity` 两侧各一次 | 已接 |

**缺口是验证，不是代码**：真实装 Sable 的端到端（建船 → 船上建门 → 开船过门）没有跑过。
另外 3.2.1 的「每 tick 用整个世界包围盒枚举子层级」是已知的性能风险，没有在真实载具数量下测过。

**一处曾存在、现已修掉的坐标系错误**：`AeroPortalsNetwork#handleSubscribe` 过去直接拿
`link.b().localOrigin()` 当世界坐标算 `ChunkPos` 与高度场 `baseX/baseZ`。对 `FrameSpace.World`
它恰好等价，对 `FrameSpace.SubLevel` 它却是船体局部坐标 —— 订阅会去几百万格外找区块。
现在改用 `endpoint.resolve(links.frameProvider()).origin()`（bc6dac5，见 PITFALLS 第 22 条）。
判据保留：凡要拿去和世界对齐的坐标，都必须来自 `endpoint.resolve(provider).origin()`，
`localOrigin` 只允许留在坐标系内部的运算里。

其余仍然留着的结构：

- `RemoteChunkStorage`：跨维度渲染接 `ClientLevel` 时，区块数据已经在这儿了。
- ~~**角点表持久化**~~：已随选点迁移到物品数据组件而解决（组件自带 Codec/StreamCodec，
  跟着物品栏一起存档与同步）；不再有"该不该给静态表定 NBT 布局"这个问题。
- `AeroPortalsConfig` 的 `maxVisiblePortals` / `nestedRenderDepth`：**已接进渲染路径**（前者限制
  每帧处理几扇门，后者作为重入守卫）；剩下的缺口是距离分级与可见性缓存，不是这两个开关。
