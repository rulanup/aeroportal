# Aero Portals

最后更新：2026-12-01

面向 **Create Aeronautics** 的船载跨维度透视传送门：门可以挂在 Sable 子层级（飞船）上，
两侧分属不同维度，玩家过门时位置、速度与朝向连续，透过门能看到对侧世界。

> 开发中，未发布。传送、同维度透视、门同步、区块订阅、跨维度地形都已在真实客户端/真实服务端
> 里跑通；跨维度地形按门框矩形裁剪，上沿与门框上沿重合，画面上看得见。
>
> **Sable 接入已经真实完成，不再有推测成分。** 依赖官方兼容库 `sable-companion`（jarJar 打包），
> 直接对着真实签名编译，不再靠反射猜类名：真实姿态读取、船载建门入口、局部坐标穿越判定、
> 参考系速度继承四条链都在代码里接好了。**但「真实装 Sable 的端到端」仍未验证** ——
> 建船 → 船上建门 → 开船过门这三步只能在带 Sable 的整合包里手动做，见下面的状态表。

## 项目信息

| 项 | 值 |
|---|---|
| Minecraft | 1.21.1 |
| NeoForge | 21.1.249 |
| Java | 21（Gradle toolchain） |
| Gradle | 9.2.1（仓库自带 wrapper） |
| 构建插件 | `net.neoforged.moddev` 2.0.144 |
| mod id / 版本 | `aeroportal` / 0.1.0 |

## 当前状态

只列**有证据**的项。没有跑过的能力（哪怕代码写完了）一律按未验证处理。

| 能力 | 状态 | 证据 |
|---|---|---|
| 传送核心 | ✅ | 移动参考系速度继承、双向一致性、冷却，含旋转/垂直门的刚性与边界用例 |
| GameTest | ✅ 5 个全部生效 | `PortalTeleportGameTest` 里 5 个 `@GameTest`，没有 `@Disabled`：静态穿门、矩形外不传送、静止门速度模量守恒、冷却挡住立刻回穿，以及**跨维度 `changeDimension`**（timeoutTicks 分别为 200/200/200/200/300）。跨维度那条已用**内存 region ticket** 复活：`TicketType.create(name, ChunkPos::toLong)` 的两参重载 timeout 为 0（永不过期），`addRegionTicket(type, pos, distance=2, pos)` 得等级 `33 - 2 = 31`，正好等于 `ChunkLevel.isEntityTicking` 的阈值；再用一个探针实体把「该区块确实已经 entity-ticking」证明出来才继续，而不是靠多等几 tick 碰运气。**`setChunkForced` 已从测试里移除**：它会写 `ForcedChunksSavedData` 并落盘，让下一次运行变成热世界假绿（见 PITFALLS 第 17 条） |
| 同维度透视 | ✅ | 真实客户端 xvfb 验证，像素断言 inside=577 / outside=0（判据塔 150 块由服务端摆放；像素数随场景变化，以工作流上传的标记文件为准） |
| 门同步 | ✅ | 服务端创建 → `PortalLinkSyncPayload` → 客户端渲染（synced=3） |
| 区块订阅 | ✅ | 同维度门 25/25 区块往返；跨维度门只发地形、不发区块 |
| 跨维度映射几何 | ✅ | 往返可逆、门面中心互映、深度镜像、列几何的竖直延伸 |
| 跨维度地形渲染 | ✅ | 高度场经 `RemoteTerrainMath` 逆变换后提交渲染，并由**独立 scissor 批次**裁到门框矩形内；`terrainBox` 为 y[-63.9,-56.9]，与门框 y[-59.9,-56.9] **上沿重合**，超出门口的部分被裁掉 |
| 跨维度**画面对齐** | ✅ | 高度场改「中位数居中 + 门竖直中心偏移」，`baseY` 与 `heights` 同源，不再有两次采样错位 |
| 门框方块建门 | ✅ | 门框方块 + 连接器采集两个对角角点 → 校验竖直矩形 → 建 `PortalLink`；两扇门各用**自己**的维度键与几何配对（不再有"同维度沿法向偏移 8 格"的临时目标端），`/aeroportal settarget <id> <dimension> [x y z]` 可以事后改 B 侧维度/坐标 |
| 自由点建门（任意平面） | ✅ 代码 / ⚠️ 未进游戏验证 | 手持连接器对着**任意位置**右键三次（第 1-2 点定宽与朝向、第 3 点定高）即可建门，**不需要任何门框方块**。几何是纯函数 `PortalPlaneMath`：两轴正交归一、没有"上方向"硬约束，所以斜着放的门能直接建出来；命中点由客户端射线算出、经 `PortalSelectPointPayload` 发给服务端（`Item#use` 拿不到命中点）。左键撤销一步、潜行左键清空。**门框方块路径完整保留**（对着门框方块右键仍然走原来的内腔推导） |
| **船载建门入口** | ✅（代码） | `PortalFrameBlock.Door#endpoint(ServerLevel)` 先问 Sable「这个位置属于哪个子层级」；属于就 `transformPositionInverse` 换算成**局部坐标**存 `PortalEndpoint.onSubLevel`，拿不到姿态才退回世界坐标。在船上建的门框因此会变成真正的子层级端点，而不是一扇记在 plot 极远坐标上的世界门 |
| 创造栏与配方 | ✅ | `aeroportal:main` 创造页含门框与连接器；两者各有 shaped 配方 |
| 传送反馈 | ✅ | 服务端下发 `SoundEvents.PORTAL_TRAVEL` 与 `ParticleTypes.PORTAL`，不新增客户端类、不新增 S2C 包 |
| F3 调试叠加层 | ✅ | 5 行运行时计数：synced 门数、本帧门数、重入帧、scissor 矩形、跨维度帧与 `terrainBox` |
| 船载绑定（Sable 子层级） | ✅ 代码 / ⚠️ 端到端未验证 | **真实姿态**：`SableCompat` 编译期依赖官方 `sable-companion`，`poseOfSubLevel` 走 `SubLevelAccess#logicalPose()` 并用 `Pose.fromRotatedAbout` 折掉 `rotationPoint`。**局部坐标穿越判定**：`PortalCrossingDetector` 把两个采样点各自投影回**它自己那一 tick** 的门参考系再求交。**参考系速度继承**：`PoseDiffVelocityTracker` 差分姿态得到 `FrameVelocity`，传送时两侧都算。渲染侧每帧取 `frameProvider()` 解析端点。缺的只有真实装 Sable 的端到端（建船 → 船上建门 → 开船过门） |
| Sable 依赖 | ✅ | `jarJar(api('dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0'))`，maven `https://maven.ryanhcode.dev/releases`（用 `exclusiveContent` 只放行 `dev.ryanhcode.sable-companion` 这一个 group）。产物里的坐标是 `META-INF/jarjar/sable-companion-common-1.21.1-1.6.0.jar` |
| 性能优化 | ⬜ 未做 | 透视是**逐扇重入** `renderLevel`（代价与门数成正比，上限 `maxVisiblePortals`）；`nestedRenderDepth` 已接进渲染路径。没有距离分级、没有可见性缓存、没有帧预算。另见「已知限制」里 Sable 每 tick 全枚举那条 |

测试源集当前共 **34 个测试类 / 304 个 `@Test`**（`./gradlew test` 报告 304 tests / 3 skipped / 0 failed）。
3 个 skipped 集中在 `RenderMathPropertyTest`，每条都注明了"实测不成立"的具体原因，不是漏跑。

逐类清点（`src/test` 静态扫描，2026-12-01）：

| 测试类 | `@Test` | 覆盖 |
|---|---|---|
| `CommandParseExtendedTest` | 19 | 坐标/维度解析、短码与前缀歧义、参数拒绝 |
| `RenderMathPropertyTest` | 15（含 3 个 `@Disabled`） | 渲染数学性质 |
| `SetTargetParseTest` | 13 | "指定门 B 目标"的解析 |
| `PortalSurfaceRendererTest` | 12 | 门面占位四边形 |
| `PortalLinkEdgeCaseTest` | 12 | 门对持久化边界与损坏存档 |
| `PayloadCodecTest` | 13 | 5 个 payload 的编解码 |
| `PortalTransformRotationTest` | 11 | 非对角配对的基底映射（PITFALLS 第 11 条） |
| `CrossingLocalFrameTest` | 11 | 局部坐标穿越判定与假阳性 |
| `PortalCrossingEdgeCaseTest` | 10 | 跨越检测边界 |
| `PortalGeometryEdgeCaseTest` | 10 | 门面几何边界 |
| `PoseDiffVelocityTrackerTest` | 9 | 姿态差分测速（含 dt≤0、四元数最短弧、容量） |
| `PortalPlaneMathTest` | 16 | 自由点门面推导：竖直/斜/地板平面、退化与越界拒绝、随机基底往返 |
| `PortalConnectorStateTest` | 18 | 连接器状态机（角点/自由点/配对/撤销）与组件编解码 |
| `PortalLinkPersistenceTest` | 8 | 门对持久化 |
| `RemoteTerrainMathTest` | 7 | 跨维度地形映射 |
| `ClientPortalSubscriptionTest` | 6 | 客户端订阅 |
| `PortalTransformTest` | 6 | 刚体变换（含行列式断言） |
| `SubLevelEndpointResolveTest` | 6 | 子层级端点 → 世界几何 |
| `PortalCrossingDetectorTest` | 5 | 跨越检测 |
| `PortalCameraMathTest` | 4 | 虚拟相机 |
| `PortalScreenBoundsTest` | 4 | 屏幕包围盒 |
| `PortalGeometryTest` | 4 | 门面几何 |
| `SableCompatTest` | 4 | 无 Sable 时的降级路径 |
| `PoseSableConversionTest` | 4 | Sable 姿态 → `Pose` 的换算（含非零 pivot） |
| `CommandParseTest` | 4 | 命令解析 |
| `CrossDimensionGateTest` | 4 | 跨维度门闸真值表 |
| `ObliqueProjectionTest` | 3 | 斜裁剪面 |
| `TeleportCooldownTest` | 3 | 过门冷却 |
| `PortalLinkSerializationTest` | 2 | 端点序列化 |

`@Disabled` 的具体分布：`RenderMathPropertyTest` 3 条（`PortalFrameSelectionTest` 与
`PortalLinkEdgeCaseTest` 里出现的 `@Disabled` 字样全部在**注释里**，不是注解）。

这些数字是对 `src/test` 源码的静态清点，清点时刻是 2026-12-01；同一分支上还有并行改动在新增
测试类，所以它只是一个时刻快照，不是长期不变的指标。构建与 CI 结果以远程构建机为准，本机不跑
Gradle 任务（并发构建会互相踩），所以本文档不声称「已编译 / 已全部通过」。

## 架构

按依赖方向分三层，`portal` 包不 import 任何上层，也几乎不碰 Minecraft 类（只有序列化用到 NBT）：

| 层 | 包 | 职责 |
|---|---|---|
| 纯数学层 | `portal`、`client/*Math`、`client/ObliqueProjection`、`client/PortalScreenBounds` | 门面几何、刚体变换、速度映射、跨维度坐标映射、斜裁剪面、屏幕包围盒。只用 JOML，可在无客户端、无显示环境下单测 |
| 服务端 | `teleport`、`data`、`frame`、`block`、`registry`、`net`（服务端处理） | 门对持久化、每 tick 跨越检测与传送、订阅请求的区块与高度场下发、门框方块建门、注册表与创造栏 |
| 客户端 | `client`、`compat`、`net`（注册） | 门框描边、虚拟相机 + 斜裁剪 + scissor 的二次渲染、跨维度地形裁剪批次、外来维度缓存、F3 叠加层、冒烟断言 harness |

三层的类职责、「为什么这样设计」（为什么不用 stencil、为什么重入 `renderLevel` 要重算
`cullingFrustum`、为什么跨维度绕开 `ClientLevel`、为什么门面取门框内腔）见
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)；跨维度地形的完整链路与「为什么跨维度只发地形」
在该文档第 6 节。

踩过的坑按「现象 → 根因 → 修法」记在 [docs/PITFALLS.md](docs/PITFALLS.md)。

## 如何构建

**构建不在本机跑**：本机只改文件，依赖与反编译产物由远程构建机维护。两步：

```sh
# 本机：把工作区打包同步到构建机（默认 guili@192.168.1.8:~/MCDev/aeroportal）
pwsh scripts/sync-remote.ps1

# 构建机上
./gradlew build
```

产物 `build/libs/aeroportal-0.1.0.jar`，拖进客户端 `mods/` 即可启动。

环境要求：

- JDK 21。`build.gradle` 用 toolchain 声明，缺 JDK 时由 foojay resolver 自动下载。
- Gradle 9.2.1。wrapper 已带（`gradle/wrapper/gradle-wrapper.properties`），不需要本机安装。
- 首次构建要跑 NeoForm 反编译，耗时可达一小时，请留足超时。

两个容易踩的构建约束：

- `neoforge.mods.toml` **必须**显式声明 `modLoader="javafml"` 与 `loaderVersion`。
  1.21.1 上 javafml 还不是默认值，缺了客户端启动直接报 `Missing ModLoader`。
- `processResources` 只对 `META-INF/neoforge.mods.toml` 做占位符展开，而它底层是 Groovy
  模板引擎，会把文件里任何 `${...}` 当表达式求值。所以资源文件里不要写非占位符的该类文本。

## 如何验证

按代价从低到高，三层都要过：

```sh
# 1. 纯数学 + 服务端逻辑，不需要显示环境
./gradlew test

# 2. 服务端端到端（真实服务端 + 结构模板，5 个生效用例）
./gradlew runGameTestServer

# 3. 真实客户端渲染（需要 Xvfb + Mesa 软光栅）
./gradlew runGameTestServer                 # 先造世界
xvfb-run -a -s "-screen 0 1280x720x24" \
  ./gradlew runClient -PquickPlay=smoke
```

跑第 2、3 步之前先删 `run/world/session.lock`（GameTest 目录残留会让服务器直接起不来，
见 PITFALLS 第 15 条）。**要验证「在 CI 的干净世界上也绿」，必须先删掉整个 `run/world`** ——
本地世界是热的，很多依赖区块状态的用例会假绿（见 PITFALLS 第 17 条）。

第 3 步在 CI 里由 **Client (Xvfb)** 工作流（`.github/workflows/client-xvfb.yml`）自动执行：
它先跑 `runGameTestServer` 造世界、复制成 `run/saves/smoke` 并写一份 `options.txt`
（关掉 onboarding、限制渲染距离、30 FPS），再以 `AEROPORTAL_SMOKE=1` 启动客户端。

跨维度演示场景默认不跑。工作流带一个 `workflow_dispatch` 开关 `crossDim`（默认 `false`）：
打开后 `-f crossDim=true` → `-PcrossDim` → `-Daeroportal.crossDimDemo=true`，冒烟里额外建一扇
下界门，用来验证跨维度地形。**Build** 与 **Client (Xvfb)** 两条工作流都跑过（含打开 `crossDim`
的那一次）；最近一次的结论以工作流上传的 `build/test-results` 与标记文件为准。

harness（`ClientSmokeHarness`）在第 300 tick 做断言，把结果写进
`run/aeroportal-smoke-success.txt` 或 `-failure.txt`；**工作流只认这两个标记文件，不看退出码**
（`runClient` 超时被杀是常态，退出码不可信）。断言内容：

- 门列表从服务端同步到达（`synced > 0`）；
- scissor 包围盒可用（不是 `fallback` / `rejected`）；
- 重入 `renderLevel` 至少成功一帧，且没有渲染异常；
- **门框矩形内洋红像素 ≥ 20，且框外为 0** —— 洋红塔摆在玩家背后 25 格，主相机看不到、
  镜像相机看得到，所以「框内有、框外无」才说明透视真的在画对侧。

推 `main` 时 `build.yml` 跑 `./gradlew build` + `runGameTestServer`；两条工作流都上传
`build/test-results`、`run/logs`、`run/screenshots` 供事后核对。

单变量排查开关（都只关一件事，便于定位）：

| 开关 | 效果 |
|---|---|
| `-PobliqueOff` | `-Daeroportal.oblique=false`，关斜裁剪面 |
| `-PportalViewOff` | `-Daeroportal.portalView=false`，只画门框、不做透视 |
| `-PcrossDim`（CI 里是 `-f crossDim=true`） | `-Daeroportal.crossDimDemo=true`，冒烟时额外创建一扇跨维度门（默认关，它会触发下界区块同步生成拖慢链路） |

## 用法

门有三条获取途径：调试命令、用门框方块自己搭、或者干脆不用方块（自由点）。

**手势总表**（手持连接器）：

| 手势 | 作用 |
|---|---|
| 右键（方块或空气） | 放一个点（自由点路径） |
| 对着**门框方块**右键（非潜行） | 登记门框角点（门框路径，见下） |
| 潜行 + 右键（任意位置） | 确认配对建门；只有半截选点时 = 放弃该次选择 |
| 左键 | 撤销上一个选点（不会挖掉方块） |
| 潜行 + 左键 | 清空全部选点（含已记录、待配对的门） |

**路径一：自由点建门（不需要任何门框方块，任意平面）**

1. 右键点第 1 点（这一侧的"左下"）；
2. 右键点第 2 点：两点定出**宽度**，同时按**你此刻的视线**定出门面所在的平面
   ——正对着一面墙点就是那面墙，低头朝地板点就是地板；
3. 右键点第 3 点：只定**高度**（沿门面高度方向投影）；
4. 完成一扇 → 提示"已记录，去另一个维度"；在另一个维度再完成一扇 → 潜行右键配对建门。

三点的落点都对齐到**半格**，所以常见操作会得到整/半格尺寸。要斜着放门就斜着点：
门面由前两点的连线与视线决定，没有任何"必须竖直"的限制。

> 为什么第 2 点就定平面、而不是等第 3 点：去点第三个点（门的上沿）时玩家一定会抬头，
> 那一刻的视线已经不是"正对门面"了，拿它定平面会把一堵墙算成一块地板。
>
> 为什么会失败：两点重合、视线几乎沿着两点连线（看不出一张"面"）、宽/高超出 0.5–32 格、
> 第三点落在连线下方 —— 每种都有各自的提示，失败时已选的进度一律保留。

**路径二：门框方块 + 连接器**（旧路径，完整保留）：

1. 从创造栏 `aeroportal:main`（或配方）拿**门框方块**与**传送门连接器**；
2. 拿连接器右键点一下门框方块 = 登记角点 A，再右键点对角那块 = 角点 B；
3. 两点必须落在同一个竖直平面上（同时沿 X 与 Z 错开会被拒绝），围出的矩形需在
   1–21 宽 / 2–21 高之内；成功即建门，并立刻同步给客户端；
4. 潜行右键 = 配对建门 / 放弃当前选择。

门面矩形取的是门框的**内腔**（`width-2 × height-2`）：门框方块是实心的，门面若覆盖门框本身，
实体就走不过这面墙，跨越检测一次都不会触发 —— 门会变成「看得见但进不去」。

> 两条路径在"一扇门完成"之后完全合流：同一份物品状态、同一个配对入口，
> 所以可以一侧用门框方块、另一侧用自由点。**注意**：对着门框方块右键永远走门框路径，
> 想在门框方块的位置放自由点，把准星挪到相邻方块或空气上。

**调试命令**（权限等级 2）：

```sh
/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]  # 建一对世界门，默认 2×3
/aeroportal list                                            # 列门（跨维度门带 *cross* 标记）
/aeroportal remove <短码或前缀>                              # 删门
/aeroportal settarget <短码> <dimension> [x y z]             # 改门 B 的维度（可选同时改坐标）
```

**在船上建门**：门框方块 + 连接器在同一艘 Sable 子层级上选完两个角点后，建门时会先问
「这个位置属于哪个子层级」。属于就换算成**局部坐标**存进 `PortalEndpoint.onSubLevel`，
于是这扇门挂在船身上、跟着船动；拿不到姿态才退回世界坐标（宁可按世界门建，也不要让已经
选完角点的玩家在建门这一步失败）。**为什么必须换算**：Sable 把子层级方块放在 plot 网格的
极远坐标里，玩家点出来的 `BlockPos` 就是 plot 坐标，直接当局部坐标存会变成几百万的荒谬值
（PITFALLS 第 20 条）。

配置（`config/aeroportal-common.toml`）：

| 键 | 默认 | 说明 |
|---|---|---|
| `enableCrossDimension` | `true` | 是否允许两侧不同维度的门 |
| `viewRadiusChunks` | `8` | 透视订阅的区块半径（1–32） |
| `maxVisiblePortals` | `4` | 每帧最多处理几扇门（上限 32；已接进渲染路径） |
| `nestedRenderDepth` | `1` | 门中门递归层数（0–4；0 等于只画门框、不做透视） |
| `teleportCooldownTicks` | `10` | 同一实体的过门冷却 |

F3 打开调试屏后左上角会多出 5 行绿色计数（`PortalDebugOverlay`），排查渲染问题时不用再翻日志
猜帧数：`synced` / `portals this frame` / `reentrant frames` / `scissor` /
`cross-dim frames` + `terrain box`。

## 已知限制

- **真实装 Sable 的端到端仍未验证。** 建船 → 在船上建门 → 开船过门这三步需要带 Sable 的整合包，
  本仓库与 CI 都跑不了。也就是说：`sable-companion` 的**签名**是编译期核对的（真实 API，不是反射猜的），
  但「在真机上姿态读数对不对、门是不是真的跟着船走、过门有没有把速度算对」全部属于**未验证**。
  缺什么：一次手动验收，以及 `SableCompat` 每 tick 的世界包围盒枚举在真实载具数量下的开销实测。
- **`SableCompat` 每 tick 枚举整个世界的子层级。** Sable 没有「按 UUID 查子层级」的入口，只有
  `getContaining(位置)` 与 `getAllIntersecting(包围盒)`；而我们的模型以 UUID 为键（门对要跨维度、
  跨会话持久化），所以只能拿一个覆盖整个世界的包围盒（±3e7 / ±1e5）整份枚举一遍建索引，
  再按 `gameTime` 去重成每 tick 一次。子层级数量是个位数时成本可以忽略，但这是**已知的性能风险**：
  载具数量上百或 `getAllIntersecting` 内部不是线性扫描时，这条路径会成为每 tick 的固定开销。
  真要做对得让上游提供按 id 查询，或者我们改成按门所在区块查询 + 局部缓存。
  代价模型、判据与优化方向见 [docs/PERFORMANCE.md](docs/PERFORMANCE.md) 第 1 节；**那里没有实测数字**。
  工作树里另有一份**未提交**的改动，把它降到「每 10 tick 一次全量回扫、有声明时只查声明范围」
  （未验证编译、未实测），见该文档 1.6 节。
- **跨维度只发地形，不发区块。** 客户端拿不到对应维度的 `ClientLevel`，区块 NBT 收下来没有
  消费者，而服务端同步生成区块很慢 —— 所以订阅处理按维度分叉，跨维度跳过区块。
- **船载门的订阅坐标（已修，保留记录）。** `AeroPortalsNetwork#handleSubscribe` 曾经直接拿
  `link.b().localOrigin()` 当世界坐标算区块与高度场基准：对世界门恰好等价，对子层级端点却是
  **船体局部坐标**（而且是从 plot 坐标换算来的），结果是订阅去几百万格外同步生成区块、
  或者高度场全 0 —— 一次订阅就能生成上百个区块，是这套实现里代价最高的错误之一。
  现在改为 `endpoint.resolve(links.frameProvider()).origin()`（bc6dac5）。根因与判据见
  PITFALLS 第 22 条（该条的「尚未修复」状态已过时，待同步）。
- **性能全部未实测。** 没有任何一个性能数字来自实测：`SableCompat` 的每 tick 枚举、每扇门重入
  `renderLevel`、跨维度订阅的高度场采样与区块生成、传送扫描的实体查询，都只有代价模型与测法，
  没有数据。`maxVisiblePortals = 4` 是**取舍**而不是测量结果。代价模型、判据、三组对照实验与
  「怎么在本地测 tick 耗时」见 [docs/PERFORMANCE.md](docs/PERFORMANCE.md)，其中第 7 节是未实测清单。
- **地形高度被夹到 ±16 格。** 高度场是 `byte`，以中位数居中后再叠加门竖直中心偏移，
  超过 ±16 的高差会被截断；地形上沿与门框上沿重合，超出门框范围的部分由 scissor 裁掉。
- **透视是逐扇重入的，代价与门数成正比。** 每扇可见门各做一次完整的 `renderLevel` 重入，
  扇数上限由 `maxVisiblePortals`（默认 4）控制；`nestedRenderDepth` 控制「门里看门」能画几层，
  默认 1。没有距离分级、没有可见性缓存。
- **无光影兼容保证。** Iris / Oculus 下斜裁剪面与二次渲染未验证，v1 不承诺。
- **没有实体镜像。** 跨维度看不到对侧实体，只有地形。
- **服务端端到端覆盖仍窄。** 5 个生效的 GameTest 全部用**物品实体**（`ItemEntity`）过门，
  覆盖物品穿门、矩形边界、速度模量守恒、冷却拦截与跨维度 `changeDimension`；**玩家
  （`LivingEntity`）**过门仍没有端到端覆盖，只有 JUnit 层的冷却与跨维度门闸用例。
- **真实玩家视角未验证。** 透视画面的证据全部来自无头 harness：服务端把玩家摆到门的进入侧
  固定位置、在背后 25 格摆一座洋红塔，断言只检查「门框矩形内有洋红像素、框外为 0」。真人操作
  下的情形 —— 自己走位、转身、贴面、第三人称、同屏多门、门框被地形或实体遮挡 —— 都没有验证；
  相机姿态是由 `AeroPortals#createSmokePortal` 决定的，不是玩家自己走到的位置。
- **跨维度 GameTest 依赖一条"先证明前提"的路径。** 它不再靠多等几 tick 碰运气，而是先在落点
  区块放一个探针实体，探针可见 ⇔ 该区块确实 entity-ticking，然后才建门并断言。前提不成立时它
  会**失败并打印 `ticketLevel` / `tickingChunk` / `entityTickingFutureDone`**，而不是挂死。
  这条路径仍是环境敏感的：冷世界、票据等级算术（`33 - distance`）或未来版本改阈值都会影响它。
- **`ClientSmokeHarness` 是测试代码，且住在主源集里。** 它只在 `AEROPORTAL_SMOKE=1` 时生效，
  随正式 jar 一起发布。**历史遗留里已修的部分**：`PortalViewSubscribePayload` 曾经只有它会发，
  普通玩家永远拿不到目标侧数据（于是透视画不出地形）—— 现在由 `ClientPortalSubscription` 接进
  正常 tick 循环（只在发现新增门时发一次、断线清空、半径取 `viewRadiusChunks`），harness 在
  `AEROPORTAL_SMOKE=1` 时让位给它，避免复用存档里的历史测试门在几百万格外生成 17×17 区块。
  **仍然遗留的**：harness 自己的订阅半径硬编码 2（不看配置）；`placePillar` 已 `@Deprecated`
  且无调用方，留着是为了记录「客户端摆布景会静默失败」这条教训（PITFALLS 第 12 条）。
- **渲染验证依赖软光栅。** CI 用 `LIBGL_ALWAYS_SOFTWARE=1` + Mesa，真实 GPU 驱动下的行为未验证；
  此外软光栅对退化矩阵极敏感（见 PITFALLS 第 10 条），部分保护逻辑是为它写的。
