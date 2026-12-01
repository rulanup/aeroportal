# 性能与已知边界

本文回答两个问题：**这套实现在什么规模下会变慢**，以及**哪些数字我其实没有**。

阅读约定（三种标记，全文一致）：

- **推导** —— 从代码里的常量算出来的，任何人可以照着复核；
- **未实测** —— 没有测量数据，只有"该怎么测"；本文不提供估算值冒充实测值；
- **已废弃** —— 曾经这么做过，现在没有了，列出来是因为它的**代价**是理解现状的前提。

一句话结论：**本文没有任何一个性能数字来自实测。** 所有"量级"都是从代码常量推导的，
所有"会不会出问题"都是判据 + 测法，不是结论。

本机不跑 Gradle（并发构建会互相踩，见 README「如何构建」），所以第 6 节的命令全部在
构建机上执行；本机只改文件。

---

## 1. 子层级枚举：为什么是「整个世界」的包围盒

> **本节必须分清两个实现。** 1.1–1.5 描述的是**已提交（HEAD）的实现**：每 tick 用覆盖整个
> 世界的包围盒枚举一次。1.6 描述**工作树里正在进行的并行改动**（未提交、未验证编译）：
> 改成"按需范围 + 周期回扫"。两者都写，是因为「树上到底是哪一份」取决于那次改动有没有落地，
> 而**它们的代价模型完全不同** —— 按 HEAD 的模型做的估算，在改动落地后会差一个数量级。

### 1.1 为什么只能整份枚举（这条约束两种实现都成立）

`SableCompat` 没有"按 UUID 查子层级"的入口 —— companion 只提供 `getContaining(位置)` 与
`getAllIntersecting(包围盒)`。而门对模型以 UUID 为键（要跨维度、跨会话持久化），所以只能
拿一个**覆盖整个世界**的包围盒整份枚举一遍，再按 UUID 建索引。
**HEAD 的实现**（工作树里的改动换成「声明范围 + 周期回扫」，见 1.6）：

```java
// SableCompat.EVERYTHING = (-3.0e7, -1.0e5, -3.0e7) .. (3.0e7, 1.0e5, 3.0e7)
CACHE.clear();
for (SubLevelAccess access : SableCompanion.INSTANCE.getAllIntersecting(level, EVERYTHING)) {
    CACHE.put(access.getUniqueId(), access);
    VELOCITY.observe(id, toPose(access.logicalPose()), gameTime);
}
```

**两个调用点**（这就是代价要乘 2 的原因）：

| 调用点 | 触发 | 用的 Level / 计数器 |
|---|---|---|
| `AeroPortals#onServerTick`（`ServerTickEvent.Post`） | 每个服务端 tick | 主世界 / `server.getTickCount()` |
| `PortalRenderHook#onRenderLevel`（`AFTER_TRANSLUCENT_BLOCKS`） | 每个渲染帧 | `minecraft.level` / `level.getGameTime()` |

去重键是 **「side + gameTime」**（`REFRESHED_AT` 的两个键 `"server"` / `"client"`），
所以：

- 专用服务器：每 tick **1** 次枚举（客户端调用点不存在）；
- 单机集成服务器：每 tick **2** 次枚举（服务端一次、渲染线程一次）。

**为什么去重键必须按 side 分开**：服务端用 `getTickCount()`、客户端用 `getGameTime()`，
是两个独立计数器。共用一个键的话，单机上两边几乎永远不相等，去重完全失效 —— 每帧枚举一次。

### 1.2 代价模型（HEAD，推导）

```
每 tick 成本 ≈ Σ_sides [ C_enum(N) + C_clear + N × (C_put + C_pose + C_observe) ]
```

- `N` = 该 Level 里的子层级数量（几艘船）；
- `C_enum(N)` = 一次 `getAllIntersecting` 的成本。**是线性惰性过滤**（见 1.3 的 javap 证据），
  但**没有计时**；
- `C_clear` = `ConcurrentHashMap.clear()`，按**桶**遍历，所以与表容量（≥16）相关，
  与 N 无关 —— N 很小时这部分是常数；
- `C_pose` = 每个子层级一次 `logicalPose()` + `Pose.fromRotatedAbout`（含 `Vector3d`/`Quaterniond` 分配）；
- `C_observe` = 一次姿态差分（四元数乘法 + 取最短弧）。

`C_enum` / `C_put` / `C_pose` / `C_observe` 全部 **未实测**。

### 1.3 什么规模下会出问题（判据，不是数字）

没有实测就不该给阈值。可判定的是"往哪个方向查"：

1. **线性基本成立，但"盒子小"不会更便宜**（最关键）。并行改动里记下的 `javap` 结论
   （**本文件未独立复核**）是：`getAllIntersecting` 转发到 `SubLevelContainer#queryIntersecting`，
   实现为 `new ListBackedFilterIterator(box::intersects, allSubLevels)` —— 对**全部**子层级的
   惰性过滤。也就是说**包围盒只影响过滤结果，不影响遍历次数**：把 ±3e7 缩到相机周围 64 格，
   遍历的仍然是 N 个。推论：每次枚举 ≈ N × 一次相交判断 + 命中项的姿态换算，
   **与盒子大小无关 —— 所以"缩小包围盒"不是优化方向，"减少枚举次数"和"减少命中项的处理"才是。**
   **测法见 6.2 的 A/B/C 三组对照**：斜率线性就继续往上扩，超线性就必须换方案。
2. **症状是"所有人一起掉 TPS"，不是某一片区域卡**。refresh 跑在服务端 tick 头部，
   推迟的是同一 tick 里所有实体的 tick；所以症状是全局均匀变慢。
3. **单机上代价乘 2**，并且多了一个 `CACHE.clear()` 窗口期问题（见 1.4 第 2 条）。

### 1.4 已知边界（两条，都不是性能问题但都在同一段代码里）

1. **只枚举主世界**。服务端调用点写死 `event.getServer().overworld()`（理由：plot 网格挂在
   维度里，而载具绝大多数在主世界）。其他维度的子层级不会进索引，那里的船载门退化为恒等姿态
   —— 表现为门停在原地、不跟船走。
2. **`clear()` 与逐条 `put` 之间有窗口期**。另一个线程此刻读 `poseOfSubLevel` 会拿到
   `empty`，而 `PortalEndpoint#resolve` 对 empty 的处理是 **`Pose.IDENTITY`**，于是那一帧
   船载门出现在**局部坐标**（即 plot 坐标，几百万格）上 —— 表现为"门闪一下 / 整帧消失"。
   `ConcurrentHashMap` 只保证数据结构安全，**没有**保证"索引整体是原子的"。正确修法是构建
   新 map 后整体替换引用（未做，见 1.5 第 2 条）。

### 1.5 优化方向（按代价从低到高）

| # | 做法 | 收益 | 风险 |
|---|---|---|---|
| 1 | **没有子层级端点就整段跳过**：`links.all()` 里不存在 `FrameSpace.SubLevel` 时不需要索引 | 世界门场景直接归零（当前**无论如何都枚举**） | 零；只是加一个前置判断 |
| 2 | **引用替换代替 clear+put**：构建新 map，最后一次 `CACHE = newMap`（字段改 `volatile`） | 顺带修掉 1.4 第 2 条的窗口期 | 低 |
| 3 | **按需刷新**：只对"被门引用的 UUID"取姿态 —— 先用 `getContaining(门上一 tick 的世界原点)` 命中，再取该 access | 成本从 O(N) 降到 O(门数) | 需要一次自举（首帧仍要全量枚举一次） |
| 4 | **降低刷新频率**（每 N tick 一次） | 线性降低枚举次数 | **不可取作为首选**：速度靠姿态差分，采样间隔一变 dt 变大、速度噪声变大，门跟船也更滞后；真要做得同时改 `PoseDiffVelocityTracker` 的判据 |
| 5 | **让上游提供按 id 查询** | 最彻底 | 依赖上游排期 |

第 1 条是 HEAD 上唯一"现在就能做且没有副作用"的优化；第 3 条是真正的结构性解法。

**注意**：第 1、2、3 条在工作树里**已经有实现**（见 1.6），但那份改动未提交、未验证编译，
也没有任何实测。本文不把"写了"当成"做完了"。

### 1.6 工作树中的并行改动（未提交、未验证编译）

写本文时工作树里有一份**未提交**的改动（`git status`：`SableCompat.java` 已修改，新增
`frame/InterestRanges.java` 与 `frame/SubLevelRefreshPolicy.java`），把枚举模型换掉了。
**它没有提交、没有验证编译、也没有任何实测**，所以下面只记录"它声称改了什么"和"落地后要
重新验证什么"，不把它当成现状。

模型分三层：

1. **声明**：调用方用 `declareInterest` / `declareInterestAround` 声明"我关心的世界范围"；
2. **决策**：`SubLevelRefreshPolicy` 决定这一 tick 是"只查声明范围"（`Ranged`）、
   "全量回扫一次"（`Full`）、还是"什么都不做"（`None`）；
3. **索引**：`CACHE` 只保留成员关系（`Indexed(access, lastSeenTick)`）；姿态仍是每次现取
   `logicalPose()`，所以索引过期**不会让门的位置变旧**，只会让新出现的船在一小段时间内查不到。

从代码里读出来的常量：

| 常量 | 值 | 含义 |
|---|---|---|
| `DEFAULT_FULL_SCAN_INTERVAL_TICKS` | 10 | 无人声明范围时全量回扫的间隔（HEAD 是每 tick） |
| `DEFAULT_FORCED_SCAN_INTERVAL_TICKS` | 20 | miss 触发的强制回扫防抖窗口 |
| `INDEX_TTL_GENERATIONS` | 400 | 索引条目 400 个**扫描代次**没被枚举到就回收（防无界增长）。<br>为什么用代次而不是 tick：服务端用 `getTickCount`、客户端用 `getGameTime`，两个计数器不同源，用 tick 会让两侧互相误杀 |
| `InterestRanges.MAX_BOXES` | 8 | 每侧最多保留几个范围 |
| `InterestRanges.MAX_PENDING` | 64 | 未消费声明的兜底上限 |
| `InterestRanges.MAX_EXTENT` | 256 | 单轴范围上限（超出按中心裁剪） |
| `InterestRanges.MERGE_GROWTH_FACTOR` | 1.25 | 合并两个盒子时允许的体积增长倍数 |

对代价模型的影响（**推导，不是实测**）：

- **两个调用点现在都会声明范围**（`PortalRenderHook` 以相机为中心 96 格、`PortalTeleportService` 以门为中心 32 格）；`AeroPortals#onServerTick` 不声明，走每 10 tick 周期全量。原实现见 `PortalRenderHook#onRenderLevel`
  未改动），所以按这份改动，实际走的是"每 10 tick 一次全量回扫" —— 也就是把 1.2 的成本**除以 10**。
  这是它唯一能确定的收益，且**完全来自常数，不来自测量**。
- 全量回扫时额外用 `getTrackingOrVehicleSubLevel(玩家)` 做一次 O(玩家数) 的精确发现，
  比包围盒枚举更准，也不依赖任何声明 —— 覆盖"玩家站在船上、船上有一扇门"这个最常见场景。
- 姿态采样间隔从 1 tick 变成最多 10 tick ⇒ `PoseDiffVelocityTracker` 的 dt 变大，得到的是
  这段时间的**平均速度**：加减速响应变钝。**这是语义代价，不是性能代价**，但用户能感觉到。
- `refresh` 失败时**不再 `clear()`**（保持旧索引 + 下一 tick 重试），于是 1.4 第 2 条那个
  "clear 窗口期"顺带消失（改成并入 + TTL 回收）。

落地后必须重新验证的（现在一条都没做）：

- **编译**（本机不跑 Gradle，见第 6 节）；
- `Ranged` 路径：现在**没有任何调用方声明范围**，等于这条主路径从没跑过；
- 10 tick 的回扫间隔对"门跟船"观感的影响（位置是现取姿态，理论上不受影响；
  但"新出现的船最多 10 tick 内查不到"要写清楚）；
- 索引 TTL 与 `velocityOfSubLevel` 的配合：条目被回收后再出现，速度会先归零一段时间。

### 1.7 怎么验证

- **拿 `C_enum`**：HEAD 里**没有任何计时器**。要数字只能在 `refresh` 的 try 首尾取
  `System.nanoTime()` 累加，每 100 tick 打一行（第 6.4 节）。工作树里的改动加了
  `full` / `ranged` / `skipped` 三个**计数**（`describe()` 里可见）与 `indexedCount()`，
  但那是"枚举了几次"，不是"花了多久" —— 两个问题别混。
- **拿 N**：`SableCompat.describe()` 会输出 `indexed=N`，但**目前仍然没有生产调用方**
  （只有 `SableCompatTest` 用它断言非空），要么临时打日志，要么在 F3 叠加层加一行。
- **判定斜率**：第 6.2 节的 A/B/C 三组对照，C−B 就是 N 的边际成本。

---

## 2. 渲染：每扇可见门一次完整重入 `renderLevel`

### 2.1 代价模型（推导）

`PortalRenderHook` 对每扇通过筛选的门各做一次：

```
算 scissor → 算虚拟相机 → camera.setup(ghost) → 算斜裁剪投影
→ prepareCullFrustum(虚拟相机) → renderLevel(...) → finally 恢复主相机视锥
```

`LevelRenderer#renderLevel` 是**整帧级别**的操作：区块网格、实体、方块实体、天气全都在里面。
所以：

```
每帧场景渲染次数 ≈ 1 + min(可见门数, maxVisiblePortals)
```

**scissor 不省这些**：它只限制光栅化后的填充区域（省 fill rate），CPU 侧的区块/实体遍历、
draw call 提交一样都不少。这就是为什么"门很小"不代表"重入很便宜"。

### 2.2 `maxVisiblePortals` 的取值依据

| 值 | 场景渲染次数 | 说明 |
|---|---|---|
| 1 | 最多 2 | 最保守；多门同屏时只画一扇，其余只有描边 |
| **4（默认）** | **最多 5** | 工程取舍：把最坏情况限制在"一帧画五遍场景"这个量级 |
| 32（上限） | 最多 33 | 配置允许，但没有数据支持它在任何机器上可用 |

**必须说清楚的一点**：默认值 4 是**取舍，不是测量结果**。它没有帧时间数据支撑 ——
既没有验证"4 在目标机器上不掉帧"，也没有验证"5 就一定掉帧"。选 4 的理由只有两条：
① 整帧渲染重入是这套实现里最贵的操作，需要一个硬上限；② 4 扇门同屏在实际场景里已经很少见。

**为什么用上限而不是"全部画"**：没有廉价的"只画这块屏幕"的路径。想真正降成本只能减少重入
次数（上限）、减少每层重入里的内容（目前没有裁剪手段），或者换成不重入的方案（未做）。

### 2.3 `nestedRenderDepth` 是乘法，不是加法

重入里的 `renderLevel` 会再次触发 `onRenderLevel`，`renderDepth` 守卫让它最多嵌套
`nestedRenderDepth` 层。于是重入次数的上界是：

```
≈ n^depth        （n = 每层可见门数，depth = nestedRenderDepth）
```

默认 `depth = 1` → 线性（每帧最多 n 次）；设成 2 且 4 扇门 → 上界 16 次整帧渲染。
**这就是默认值是 1 而不是 2 的原因** —— "门里能看见门"是一个视觉收益，代价是幂级的。

### 2.4 已有的预算护栏（都在 `PortalRenderHook` 里）

| 护栏 | 值 | 作用 |
|---|---|---|
| 维度过滤 | `link.dimA() == 当前维度` | 只画本维度的门（不对称：另一维度的门不画） |
| 贴面跳过 | `signedDistance < 0.75` | 相机贴在门平面时跳过 —— 退化矩阵会让软光栅卡死，不只是性能问题 |
| 距离跳过 | `origin.distance(camera) > 128` | 虚拟相机坐标会爆掉 |
| 扇数上限 | `maxVisiblePortals` | 见 2.2 |
| 熔断 | 任一次 `Throwable` → `reentrancySupported = false` | 之后**永久**不再尝试重入，退化成"只画门框"；避免每帧刷异常 |
| 单变量开关 | `-Daeroportal.portalView=false` | 完全关掉透视，用于隔离问题 |

### 2.5 怎么验证

- **重入次数**：F3 里 `reentrant frames` 是累计值。取两次读数，`Δ / 秒 ÷ 帧率` = 每帧
  平均重入次数 —— 这个数就是渲染代价的驱动量，比"帧时间"更容易解释。
- **帧时间**：F3+3 的图表（键位以游戏内 F3 提示为准）；或外部帧时间工具。
- **不要用 CI 的数字**：CI 是 `LIBGL_ALWAYS_SOFTWARE=1` + Mesa 软光栅，只适合相对比较。
- **单变量**：`-PportalViewOff`（`-Daeroportal.portalView=false`）跑同一场景，差值就是
  透视 pass 的总成本。

---

## 3. 跨维度地形：只发地形、不发区块

### 3.1 为什么不发区块（三个原因，缺一不可）

1. **没有消费者。** 客户端拿不到对应维度的 `ClientLevel`（构造强依赖 `ClientPacketListener`，
   见 ARCHITECTURE 5.3），区块 NBT 收下来存进 `RemoteChunkStorage` 之后**没有任何一处代码会读它**。
2. **服务端代价是同步的。** `target.getChunk(x, z, ChunkStatus.FULL, true)` 最后一个参数
   `true` 是"需要就生成"，在服务端线程上阻塞。冷世界里这是**真生成**，不是读缓存。
3. **每区块一个包。** `handleSubscribe` 是逐个 `sendToPlayer(new PortalChunkPayload(...))`，
   不是批量；每个区块还要 `ChunkSerializer.write` 序列化一次。

所以 `handleSubscribe` 里有一条显式分叉：`sameDimension` 为真才发区块，跨维度只发
`PortalTerrainPayload`。这是**一条条件**而不是"顺手跳过" —— 将来接上跨维度 `ClientLevel`
时把它改成恒真即可。

### 3.2 数据量级（推导）

| 数据 | 大小 | 怎么来的 |
|---|---|---|
| 地形 payload | **≈ 291 字节** | 维度名 varint(1)+19 + 3×int(12) + `size` varint(1) + `BYTE_ARRAY` varint(2)+256 |
| 其中高度数组 | 256 字节 | `16 × 16`，每列一个 `byte` |
| 区块 payload **数量** | **289**（radius 8）/ **25**（radius 2） | `(2r+1)²`，r 由 payload 夹到 1..16 |
| 单个区块 NBT 大小 | **未实测** | 取决于区块内容与方块实体数量 |

也就是说：跨维度的一次订阅在网络上大约 0.3 KB，同维度的一次订阅是 289 个区块 NBT
（**未实测**总量，但数量级由 `(2r+1)²` 决定，且每个都要同步生成 + 序列化 + 单独发包）。

### 3.3 采样本身的成本（地形不是免费的）

高度场是服务端现采的：`surfaceYAt` 从 `y = 70` 往下扫第一块非空气方块。

```
256 列 × 最多 70 次 getBlockState = 上限 17,920 次方块查询 / 次订阅
```

这是**同步**跑在服务端线程上的。所以"只发地形"的正确表述是：
**地形便宜是因为成本有上界且不触发区块生成，不是因为它零成本。**

另外两个刻意的小代价：

- 高度是 `byte` 且夹到 ±16（远处的山会被压平）—— 这是精度上限，也是 payload 只有 256 字节的原因；
- 换成 `short` 会把高度数组从 256 B 变成 512 B（payload ≈ 547 B），量级仍然很小，但**没做**。

### 3.4 怎么验证

- **实际发了多少区块**：服务端日志 `sent N chunks + terrain for portal ... in <dim>`，
  跨维度时 N 恒为 0（这就是"只发地形"的可观察证据）。
- **地形到没到 / 画没画**：F3 的 `terrain box` 与 `cross-dim frames` 两个计数。
- **采样耗时**：在 `handleSubscribe` 的采样循环前后临时计时（第 6.4 节），
  分别在下界与末地各测一次 —— 下界的扫描深度与主世界完全不同。

---

## 4. 传送扫描：每 tick 每扇门两次实体查询

### 4.1 搜索盒（推导）

```java
// PortalTeleportService#boundingBox：门四角的 AABB，先补 0.5 格厚度
return new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(0.5);
// handleSide：再外扩 2.0 格搜索边距
AABB search = boundingBox(geometry).inflate(SEARCH_MARGIN);   // SEARCH_MARGIN = 2.0
```

**为什么要先 `inflate(0.5)`**：门是**零厚度**的矩形，四角 AABB 在法向上是一个平面，
退化成平面之后 `getEntities` 的段相交判断会退化成"恰好相交"，实体会漏。

按内腔尺寸算出来的搜索盒（推导）：

| 门内腔 | 补厚度后 | 加边距后 | 体积 |
|---|---|---|---|
| 2×3（默认/命令建门） | 3×4×1 | **7×8×5** | 280 格³ |
| 21×21（上限） | 22×22×1 | 26×26×5 | 3380 格³ |

### 4.2 每 tick 的查询次数（推导）

```
onServerTick
  └─ for each link
       ├─ handleSide(link, true)   → level.getEntitiesOfClass(Entity, search)   // A 侧维度
       └─ handleSide(link, false)  → level.getEntitiesOfClass(Entity, search)   // B 侧维度
```

所以 **每扇门每 tick 2 次实体查询**，而且两次查询落在**两个（可能不同的）维度**上。
原版的成本 ∝ 搜索盒覆盖的 section 数 × 其中的实体数（`EntitySectionStorage` 按 16³ 段索引，
不是按格采样）：7×8×5 最多覆盖 **2×2×2 = 8 个段**。

结论：这条路径的代价主要**不随门数线性增长**，而是随"搜索盒里有多少实体"增长 ——
刷怪塔、鸡场、掉落物堆才是它的放大项，而不是门本身。

### 4.3 分配与表增长（推导）

- 盒内每个实体每 tick 一次 `new Sample(current, tick)`（record，内含一个 `Vector3d`）
  + 一次 `HashMap.put` —— 覆盖旧值也照样分配；
- `samples` 表按实体 UUID 增长，`prune` **每 tick 全表扫一遍**删除 40 tick 前的条目
  （`SAMPLE_MAX_AGE = 40`）。表大小 ≈ 最近 40 tick 内在任一搜索盒里出现过的实体数；
- 另外每 tick 一次 `links.all()` → `data()` → `getDataStorage().computeIfAbsent(...)`：
  一次 map 查找，可忽略但确实每 tick 一次。

### 4.4 怎么验证

- **表大小**：在 `prune` 前后临时打印 `samples.size()`，与"盒子里的实体数"对照。
- **扫描成本**：在 `onServerTick` 的循环前后临时计时（第 6.4 节），分别在
  "空场景"与"刷怪场"两个世界各测一次 —— 差值就是实体密度带来的成本。
- **功能面回归**：改这段代码后必须重跑 `runGameTestServer`（5 个用例覆盖穿门、矩形外、
  速度守恒、冷却、跨维度）。

---

## 5. 已废弃 / 已移除的做法

这些不是"性能优化"，但其中三条本来会造成可观的真实开销或**假绿**，列在这里是因为
"为什么现在不这么做"是理解当前实现的前提。

| # | 曾经的做法 | 为什么移除 | 现在 |
|---|---|---|---|
| 1 | GameTest 里对落点区块 `setChunkForced(true)` | 写 `ForcedChunksSavedData` **并落盘** → 下一次运行变热世界假绿；且冷世界 200 tick 内实体仍未落位 | 内存 region ticket + 探针实体先证明前提（PITFALLS 16/17/18） |
| 2 | 用反射猜 Sable 类名 | 猜错是**静默**的：与"Sable 没装"在可观察行为上完全一样 | 编译期依赖官方 `sable-companion` |
| 3 | 每 tick 全量重发订阅 | 一次订阅服务端就要同步生成 `(2r+1)²` 个区块，每 tick 重发会把服务端打满 | 只在发现"新增门"时发一次；断线清空（`ClientPortalSubscription`） |
| 4 | 只有冒烟 harness 会发订阅 | 普通玩家永远拿不到目标侧数据 → 透视画不出地形（PITFALLS 19 的同类缺口：消费端齐了，生产端只有 CI） | `ClientPortalSubscription` 接生产 tick 循环；`AEROPORTAL_SMOKE=1` 时 harness 独占（避免复用存档里的历史测试门在几百万格外生成 17×17 区块） |
| 5 | `handleSubscribe` 用 `link.b().localOrigin()` 当世界坐标 | 对船载门它是**船体局部坐标** → 订阅去几百万格外同步生成区块（一次订阅能生成上百个区块，是本文列出的最贵错误） | `endpoint.resolve(links.frameProvider()).origin()`（bc6dac5） |
| 6 | 客户端自己摆判据塔（`placePillar`） | 未加载区块上 `setBlockAndUpdate` 静默失败（`blocks=0`），断言对着空场景跑 | 服务端摆（`AeroPortals#createSmokePortal`）；客户端方法保留但已 `@Deprecated` 且无调用方 |

第 1 条的价值是**纪律**，不只是修法：**不要用会落盘的 API 解决测试里的加载问题**。
判断标准是"这个副作用会不会改变下一次运行的环境" —— 会，就必须换成纯内存手段。

---

## 6. 怎么在本地测性能

> 全部命令在**构建机**上执行。本机不跑 Gradle（并发构建会互相踩）。

```sh
ssh guili@192.168.1.8
cd ~/MCDev/aeroportal
export JAVA_HOME=$HOME/.sdkman/candidates/java/21-tem
```

### 6.1 `-PsableMod` 到底做了什么

`build.gradle`（33–62 行）里有三个任务/条件：

| 名字 | 作用 |
|---|---|
| `fetchSable` | 首次把 `sable-neoforge-1.21.1-2.0.6.jar` 从 `maven.ryanhcode.dev` 下到 `build/sable/` |
| `installSableMod` | `Copy`：`build/sable/*.jar` → `run/mods/` |
| `if (project.hasProperty('sableMod'))` | **只有传了 `-PsableMod`**，才把 `installSableMod` 挂到 `runClient` / `runServer` / `runGameTestServer` 的前置 |

所以：

```sh
./gradlew runClient -PsableMod          # run/mods 里有 Sable 2.0.6 → SableCompat.isAvailable() 为 true
./gradlew runGameTestServer -PsableMod  # 带 Sable 的服务端端到端（CI 的 Sable 场景同路径）
./gradlew runClient                     # 不带 → run/mods 里没有 Sable → 走 companion 的安全默认实现
```

**为什么不走依赖配置**：ModDevGradle 2.x 没有 ForgeGradle 的 `modRuntimeOnly`，而且把 jar
放进 `run/mods` 正好复现玩家的真实加载路径 —— 验的就是这条路径。Sable 自带 jarJar 的
Rapier / companion / Veil，`create` 与 `flywheel` 都是 optional，所以**单独一个 jar 就能启动**。

想切回"没装 Sable"：删掉 `run/mods/sable-neoforge-1.21.1-2.0.6.jar`（或直接不传 `-PsableMod`，
但注意已经拷进去的 jar 不会被自动删掉）。

### 6.2 三组对照（唯一能拿到"枚举成本"的办法）

| 组 | 条件 | 量到的是 |
|---|---|---|
| **A** | 不传 `-PsableMod` | 基线：`refresh` 只做一次 `isAvailable()` 检查后 `clear` |
| **B** | 传 `-PsableMod`，世界里 **0 艘船** | 调用本身 + `clear` 的成本（枚举返回空集合） |
| **C** | 传 `-PsableMod`，世界里 **N 艘船**（N = 1 / 10 / 50） | N 的边际成本 |

- **B − A** ≈ `getAllIntersecting` 的固定开销；
- **C − B** ≈ 每个子层级的边际开销；把 N 与差值画出来，**斜率就是结论**（线性 / 超线性）。
- 每组都必须在**冷世界**上跑（删 `run/world`）。热世界的数字不代表新世界 —— 这条纪律
  来自 PITFALLS 17，代价是一整轮"本地绿 CI 红"。

### 6.3 怎么看 tick 耗时

1. **服务端 tick 报告（首选）**：`/debug start` → 跑固定时长（如 60 秒）→ `/debug stop`，
   报告写到 `run/debug/`（世界目录下），看 `tick` 段的分项占比。这是原版 profiler，
   能区分"是 tick 里的哪一段"。
2. **超时日志（最省事的粗判）**：单 tick 超过 50 ms 时原版会打
   `Can't keep up! Is the server overloaded? Running X ms or Y ticks behind`，
   `X` 就是超出的量。只适合判"有没有变坏"，不给分项。
3. **我们自己的计数（F3，`PortalDebugOverlay`）**：
   `synced` / `portals this frame` / `reentrant frames` / `frames with portals` /
   `scissor` / `cross-dim frames` + `terrain box`。
   `Δ(reentrant frames) / 秒 ÷ 帧率` = 每帧平均重入次数（见 2.5）。
4. **帧/刻曲线**：F3+3 的图表（键位以游戏内 F3 提示为准）。
5. **别把软光栅当 GPU**：CI 是 `LIBGL_ALWAYS_SOFTWARE=1` + Mesa，只能做相对比较。

### 6.4 需要临时加计时的两个位置（当前都没有计时器）

| 位置 | 加什么 | 得到 |
|---|---|---|
| `SableCompat#refresh` | try 首尾 `System.nanoTime()` 累加，每 100 tick 打一行（含 `CACHE.size()`） | `C_enum` 与 N |
| `PortalTeleportService#onServerTick` | 循环前后同样计时 | 每 tick 两次实体查询的成本 |

纪律：**临时计时不要提交**。CI 会跑 GameTest，日志刷屏会淹掉真失败。

### 6.5 记录表（空模板 —— 填了才有数字）

| 场景 | N | MSPT | tick 段占比 | reentrant/s | 备注 |
|---|---|---|---|---|---|
| A 无 Sable | 0 | 未实测 | | | |
| B 有 Sable，0 艘船 | 0 | 未实测 | | | |
| C1 有 Sable，1 艘船 | 1 | 未实测 | | | |
| C10 | 10 | 未实测 | | | |
| C50 | 50 | 未实测 | | | |

---

## 7. 未实测清单（汇总）

**这张表是本文最重要的部分。** 表里每一行都意味着：现在讨论"性能好不好"没有依据。

| 项 | 状态 | 缺什么 |
|---|---|---|
| `getAllIntersecting` 单次开销 | **未实测** | 6.4 的临时计时 |
| `getAllIntersecting` 是否线性 | **有 javap 证据**（惰性过滤全部子层级；本文件未独立复核），**无计时** | 6.2 的斜率 |
| 单次 `refresh` 总耗时（含 clear/put/pose/observe） | **未实测** | 同上 |
| 真实载具数量下的每 tick 开销 | **未实测** | 真实 Sable 整合包 + 6.2 |
| 每扇门重入 `renderLevel` 的帧时间成本 | **未实测** | 真实 GPU 上的帧时间 |
| 真实 GPU / Iris 下的渲染代价 | **未实测** | 同上（软光栅不可外推） |
| 单个区块 NBT 的序列化大小与耗时 | **未实测** | 在 `handleSubscribe` 里打 `tag.sizeInBytes()` |
| 一次订阅的采样耗时（256 列 × ≤70 次 `getBlockState`） | **未实测** | 下界 / 末地各测一次 |
| 玩家（`LivingEntity`）过门路径的开销 | **未实测** | 现有 GameTest 全用 `ItemEntity` |
| `maxVisiblePortals = 4` 是否合适 | **未实测**（取舍，不是测量结果） | 见 2.2 |
| 工作树改动的实际收益（每 10 tick 回扫 vs 每 tick） | **未实测**（只由常数推导出"除以 10"） | 改动提交 + 编译 + 6.2 三组对照 |
| `Ranged` 路径（有人声明范围后只枚举该范围） | **从未跑过**（当前无调用方声明） | 调用点接上声明后重测 |
| 客户端门面持续粒子与靠近音效（`ClientPortalEffects`：每 2 tick、距离 24 格内、单 tick 上限 48 粒、4.5 格内每 80 tick 低频音效） | **未实测**（仅有代码常量与纯函数距离/上限单测，无真机帧时间对比） | 真实 GPU 上多门场景对照帧时间 |

维护纪律：**任何一行拿到数字后，把它写成"条件 + 数字 + 日期 + 机器"，并保留 6.2 的对照组。**
单个数字（没有对照）在这里没有意义 —— 它无法区分"是这条路径贵"还是"这台机器慢"。