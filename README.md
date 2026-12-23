# Aero Portals

最后更新于 2026-12-23

AeroPortal 为 Minecraft 1.21.1 提供双向传送门、跨维度透视和 Sable 移动结构绑定。项目处于开发阶段，尚未发布。

## 0.1.6-Hotfix1 退出世界与 Create 动画

- 修复集成服关闭时的区块卸载重试。已完成保存依赖、仍有生成引用的区块会在本轮队列排空后重新提交原回调，让服务端继续处理生成任务。保留原版卸载条件和保存流程。
- 远端 Sable 结构新增 Create 6.0.10 大小齿轮、转动轴、机械臂动画。客户端和服务端都需安装此版本。只同步渲染用的转速、动作进度、关节目标、护目镜和夹持物品种类。夹持物不含自定义组件。仍由原生渲染器处理本地跟踪的结构。
- 异维已加载结构有动力且处于观察订阅中时，目标维度维持正常方块实体更新，不添加常驻区块票。切换维度时清空旧视图和订阅，退出时禁止旧世界再次写入 Sable 索引。
- 切维度时丢弃上一世界待补的方块更新和低帧率采样。对 Sable 2.0.1，玩家离开维度时先从原维度的结构追踪列表移除，避免延迟的移除包误作用于新维度同坐标结构。
- 保留默认递归上限 4 和自适应阈值 8 FPS。低帧率降到一层时，只遮住超出上限的嵌套门。帧率恢复后自动恢复内层透视。实机覆盖了无 Sodium 和 Sodium 0.8.12 下的两层透视、512 格穿门、主世界与末地往返及同进程重进。

## 0.1.6 透过传送门观察 Sable 结构

船载门使用子层级的插值姿态确定门的位置。门后独立运动的结构按目标维度和子层级 UUID 单独处理，不要求它们绑定任何传送门。Sable 已经在当前客户端绘制的结构继续使用原生渲染。跨维和未追踪的远端结构使用只读的方块区段与姿态快照。两端均需更新 AeroPortal 才能获得新增同步。

区段网格在地块局部坐标中构建，转动和平移只更新变换。区段改变时同时作废相邻网格，退出观察范围时回收。沿用 24 格门口订阅距离、客户端递归深度与低帧率降级配置。远端只读取已加载的 Sable 结构，不传输方块实体私有 NBT，也不模拟远端 Flywheel 动画。

## 0.1.5 空间锚定器删除与撤销

在删除模式中，右键选中入口，再对准它右键确认。默认删除同一配对的两个入口，确认时按住 Shift 只删除当前入口。单向门只删除自身。红色轮廓标出当前维度内受影响的入口，左键取消选择。拆坏门框会解除整组连接。

手持锚定器，在删除模式下潜行右键空气可撤销自己最近一次确认删除。每人只保留一条记录，有效期为 5 分钟，服务器关闭时清空。潜行右键普通方块可继续切换模式。撤销只恢复传送门和链接关系，不复制设备、物品或方块。门洞被占用时，清空后可在时限内重试。保留入口变动、原结构缺失或权限不足时会拒绝恢复。

## 0.1.4 打火石建门

用 8 个铁锭围住 1 颗末影珍珠可合成 8 块门框。搭建包含四角的竖直矩形，内部留空，净宽 1–19 格、净高 2–19 格。用原版打火石右键内壁，看到呼吸灯后，在 5 分钟内点燃另一扇净宽和净高都相同的门框。可跨维度配对。每位玩家独立选门，潜行持打火石右键门框或退出服务器可取消等待。

第一扇点燃和第二扇展开成功各消耗 1 点基础耐久，创造模式免费。展开期间请把打火石留在物品栏里。拆掉任一门框方块会解除双向连接。

空间锚定器沿用 `aeroportal:portal_connector`，合成时四角放紫水晶碎片，上中放末影之眼，中间放下界之星，左右各放 1 个下界合金锭，下中放回响碎片。

## 0.1.3 完整发行

合并同维和跨维列车、曲线与虚拟轨道边、乘客与控制器交接、[管道与机械泵](docs/PORTAL-PIPES.md)、升降机、门框 V2、空间锚 V3、Sodium 兼容及幽灵骑乘保护。构建和验证步骤见 [0.1.3 集成说明](docs/RELEASE-0.1.3.md)。

## Sodium 客户端

本地交付版已修复首次网格提交后丢失门框更新、移动船门出门首帧被覆盖和同维 Create 升降机相机提前过门的问题。历史 Sodium V1 已完成 216 轮常规性能采样。0.6.13 仍可能出现远景边缘短暂窄缝，Sodium 长测提前终止，完整范围见 [兼容文档](docs/SODIUM.md)。

客户端可以不装 Sodium。需要时请选择 **NeoForge 1.21.1 版 Sodium 0.6.13 或 0.8.12**，并先核对 Sable 和 Veil 的版本。服务端只需要 AeroPortal 和玩法所需的模组。请勿同时安装 Embeddium。

- [版本匹配、离线编译与渲染调用链](docs/SODIUM.md)
- [Create 电梯用法和验证流程](docs/CREATE-LIFT.md)
- [空间锚定器 V3 交互与模型](src/main/java/com/aeroportal/client/anchor)

已在 Intel UHD 客户端检查普通、水平、倾斜、递归和跨维门，包含真实 Sable 刚体、双船穿越、Create 同维与跨维电梯和 YSM 选点。独立服的移动门使用两端协商的姿态同步，建议双方同时更新 AeroPortal。Veil 的间接球光计算着色器在该驱动上有编译错误。各组合的实测范围和限制见兼容文档，不能推及其他整合包、光影或任意 Sodium 版本。

跨越本地已加载区块时，EntityCulling 1.10.5 的主相机结果与门内绘制单独处理。超出客户端区块范围或跨维时，远端快照不包含箱子这类方块实体的完整渲染。0.6.13 的独立服移动门测试中曾有一帧近地形缺失，后续三轮逐帧复测未复现。Sable 1.2.2 还曾出现一次退出时卡在区块卸载的现象，后续多次保存和重进均正常，原因尚未确定。

## 项目信息

| 项 | 值 |
|---|---|
| Minecraft | 1.21.1 |
| NeoForge | 21.1.249 |
| Java | 21（Gradle toolchain） |
| Gradle | 9.2.1（仓库自带 wrapper） |
| 构建插件 | `net.neoforged.moddev` 2.0.144 |
| mod id / 版本 | `aeroportal` / 0.1.6-Hotfix1 |

## 当前状态

只列**有证据**的项。没有跑过的能力（哪怕代码写完了）一律按未验证处理。

| 能力 | 状态 | 证据 |
|---|---|---|
| 传送核心 | ✅ | 移动参考系速度继承、双向一致性、冷却，含旋转/垂直门的刚性与边界用例 |
| GameTest | 已运行 | 带 Create 6.0.10 和 Sable 1.2.2 的服务器实测单独记录。测试数量随编译源集、运行模组和命名空间变化 |
| 同维度透视 | ✅ | 真实客户端 xvfb 验证，像素断言 inside=577 / outside=0（判据塔 150 块由服务端摆放；像素数随场景变化，以工作流上传的标记文件为准） |
| 门同步 | ✅ | 服务端创建 → `PortalLinkSyncPayload` → 客户端渲染（synced=3） |
| 区块订阅 | 已验证 | 服务端 PortalViewStreamer 按靠近门口的玩家流式发送目的地周围的区块快照，并回收离开的区域 |
| 跨维透视 | 已验证 | 独立 FBO、远端方块网格、实体镜像及目标维度光照和雾。流式数据到齐前画面会逐步补全 |
| 空间锚定器 V3 | 已验证部分组合 | Sodium 0.8.12 与 YSM 2.6.5 的独立客户端完成六步选点、双持、换手和重载 |
| 门框方块建门 | ✅ | 门框方块 + 连接器采集两个对角角点 → 校验竖直矩形 → 建 `PortalLink`；两扇门各用**自己**的维度键与几何配对（不再有"同维度沿法向偏移 8 格"的临时目标端），`/aeroportal settarget <id> <dimension> [x y z]` 可以事后改 B 侧维度/坐标 |
| 自由点建门（任意平面） | 已测水平与倾斜配对 | 手持连接器对着**任意位置**右键三次（第 1-2 点定宽与朝向、第 3 点定高）即可建门，**不需要任何门框方块**。几何是纯函数 `PortalPlaneMath`：两轴正交归一、没有"上方向"硬约束，所以斜着放的门能直接建出来；命中点由客户端射线算出、经 `PortalSelectPointPayload` 发给服务端（`Item#use` 拿不到命中点）。左键撤销一步、潜行左键清空。**门框方块路径完整保留**（对着门框方块右键仍然走原来的内腔推导） |
| **船载建门入口** | ✅（代码） | `PortalFrameBlock.Door#endpoint(ServerLevel)` 先问 Sable「这个位置属于哪个子层级」；属于就 `transformPositionInverse` 换算成**局部坐标**存 `PortalEndpoint.onSubLevel`，拿不到姿态才退回世界坐标。在船上建的门框因此会变成真正的子层级端点，而不是一扇记在 plot 极远坐标上的世界门 |
| 创造栏与配方 | ✅ | `aeroportal:main` 创造页含门框与连接器；两者各有 shaped 配方 |
| 传送反馈 | ✅ | 服务端下发 `SoundEvents.PORTAL_TRAVEL` 与 `ParticleTypes.PORTAL`，不新增客户端类、不新增 S2C 包 |
| F3 调试叠加层 | 已接入 | 通过 NeoForge DebugText 添加传送门计数、裁剪、Sable 与虚拟相机信息 |
| 船载绑定（Sable 子层级） | 已测动态透视 | 按逻辑姿态判定穿越，按 Sable 插值姿态同步画面与门框。在集成服和本机独立服都验证了两艘不同运动结构之间的穿越，独立服另测单船到固定出口 |
| Sable 依赖 | ✅ | `jarJar(api('dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0'))`，maven `https://maven.ryanhcode.dev/releases`（用 `exclusiveContent` 只放行 `dev.ryanhcode.sable-companion` 这一个 group）。产物里的坐标是 `META-INF/jarjar/sable-companion-common-1.21.1-1.6.0.jar` |
| 性能优化 | 部分已测 | 按深度复用 FBO、共享烘焙预算，Sodium 复用原生区段并缓存远端静态顶点。每个可见同维门仍要额外绘制一次世界 |

历史 Sodium V1 构建的 JUnit 共 1,108 项，1,105 项通过，`RenderMathPropertyTest` 保留原有 3 项跳过。AeroPortal 的 160 项 GameTest 在随机位置和指定的区块边界全部通过。包含其他模组的 228 项全量测试仍有 4 项失败。Create 两项压路机必测和 Sable 两项物理可选测试在施工前后同种子下的断言、坐标和数值完全相同。具体记录见本机交付目录中的 `reports/TESTS.md`。

早期测试逐类清点（`src/test` 静态扫描，2026-12-01）：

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

上表保留 2026-12-01 的静态清点，便于查找早期测试。当前版本的测试总数以本轮独立构建生成的 JUnit XML 和 GameTest 日志为准。

## 架构

按依赖方向分三层，`portal` 包不 import 任何上层，也几乎不碰 Minecraft 类（只有序列化用到 NBT）：

| 层 | 包 | 职责 |
|---|---|---|
| 纯数学层 | `portal`、`client/*Math`、`client/ObliqueProjection`、`client/PortalScreenBounds` | 门面几何、刚体变换、速度映射、跨维度坐标映射、斜裁剪面、屏幕包围盒。只用 JOML，可在无客户端、无显示环境下单测 |
| 服务端 | `teleport`、`data`、`frame`、`block`、`registry`、`net`（服务端处理） | 门对持久化、每 tick 跨越检测与传送、订阅请求的区块与高度场下发、门框方块建门、注册表与创造栏 |
| 客户端 | `client`、`compat`、`net`（注册） | 门框描边、虚拟相机 + 斜裁剪 + scissor 的二次渲染、跨维度地形裁剪批次、外来维度缓存、F3 叠加层、冒烟断言 harness |

三层的类职责、「为什么这样设计」（为什么不用 stencil、为什么重入 `renderLevel` 要重算
`cullingFrustum`、为什么跨维度绕开 `ClientLevel`、为什么门面取门框内腔）见
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。当前的远端区块、地形网格、Sable 插值和状态隔离见
[docs/SODIUM.md](docs/SODIUM.md)。

踩过的坑按「现象 → 根因 → 修法」记在 [docs/PITFALLS.md](docs/PITFALLS.md)。

## 如何构建

本机使用 Java 21 和仓库自带的 Gradle Wrapper。完整发行需要 libs 中的 Create 6.0.10、配套 create-jij 和 Mekanism 10.7.19.85 编译依赖。完整清单和开发构建方式见 [构建说明](docs/RELEASE-0.1.3.md)。

```sh
./gradlew --max-workers=1 build fullRelease
```

Windows PowerShell 中可运行 `.\gradlew.bat --max-workers=1 build fullRelease`。原有构建机流程仍可按需使用 `pwsh scripts/sync-remote.ps1`，在目标机项目目录运行 Wrapper。此次所有构建和实测均在本机完成。

产物为 `build/libs/aeroportal-0.1.6-Hotfix1.jar`。在客户端和服务端的 `mods` 目录各放一份，避免同一模组的多个旧版本共存。Gradle 只在编译期解析指定的 Sodium 接口，离线参数及渲染版本说明见 [Sodium 文档](docs/SODIUM.md)。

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

# 2. 服务端端到端（真实服务端和结构模板）
./gradlew runGameTestServer

# 3. CI 客户端渲染（Xvfb + Mesa 软光栅）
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

推 `main` 时 `build.yml` 跑显式开发构建 `./gradlew build -PdevelopmentJar=true` + `runGameTestServer`；两条工作流都上传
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
| `nestedRenderDepth` | `4` | 嵌套绘制预算。配置范围 0–5，旧值 0 和 1 会按现有迁移规则恢复为 4 |
| `teleportCooldownTicks` | `10` | 同一实体的过门冷却 |

F3 调试屏左侧的绿色计数来自 `PortalDebugOverlay`，可查看已同步链接数、本帧门数、重入次数、裁剪区域与跨维绘制信息。

## 已知限制

- 每帧最多绘制的门数由 `maxVisiblePortals` 控制，默认 4。每对激活门包含两个方向。`nestedRenderDepth` 默认 4，嵌套视图继续受动态预算保护。
- 跨维视图依赖有限范围的区块快照。门后首次加载、远距离快速移动和异步更新可能出现延迟。方块实体、流体、透明层排序与光影不能视为和完整客户端世界等价。
- 船载端点依赖目标子层级已同步且能解析。SableCompat 通过范围查询和周期扫描更新索引。上百艘船时的成本仍需实测。
- 本轮未给 Iris 光影或其他渲染后端作兼容保证。见 [Sodium 版本及验证边界](docs/SODIUM.md)。
- 性能读数限于报告中的指定硬件、画质和世界。[早期性能分析](docs/PERFORMANCE.md)保留原有的代价模型和服务端测量思路。
- GameTest 的跨维用例依赖落地区块进入 entity-ticking 状态。CI 软光栅和真实核显分开验收。客户端冒烟程序只在显式设置 `AEROPORTAL_SMOKE=1` 时启用。
