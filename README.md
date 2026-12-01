# Aero Portals

最后更新：2026-12-01

面向 **Create Aeronautics** 的船载跨维度透视传送门：门可以挂在 Sable 子层级（飞船）上，
两侧分属不同维度，玩家过门时位置、速度与朝向连续，透过门能看到对侧世界。

> 开发中，未发布。传送、同维度透视、门同步、区块订阅、跨维度地形都已在真实客户端/真实服务端
> 里跑通；跨维度地形现在按门框矩形裁剪，上沿与门框上沿重合，画面上看得见。
> 船载绑定（Sable 子层级姿态）仍然只有探测桩 —— 具体到哪一步、差什么，见下面的状态表。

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
| GameTest | ✅ 5 个 | 静态穿门、矩形外不传送、静止门速度模量守恒、冷却挡住立刻回穿、跨维度 `changeDimension`。5 个都设了 `timeoutTicks = 200`，最近一次运行 **5/5 通过、连跑 3 次稳定**。跨维度用例的下界侧固定用近原点坐标，并对落点区块显式 `setChunkForced` —— 落点区块只是"已加载"还不够，必须真的进入 entity-ticking 才查得到新实体（见 PITFALLS 第 16 条） |
| 同维度透视 | ✅ | 真实客户端 xvfb 验证，像素断言 inside=555 / outside=0（判据塔 150 块由服务端摆放） |
| 门同步 | ✅ | 服务端创建 → `PortalLinkSyncPayload` → 客户端渲染（synced=3） |
| 区块订阅 | ✅ | 同维度门 25/25 区块往返；跨维度门只发地形、不发区块 |
| 跨维度映射几何 | ✅ | 往返可逆、门面中心互映、深度镜像、列几何的竖直延伸 |
| 跨维度地形渲染 | ✅ | 高度场经 `RemoteTerrainMath` 逆变换后提交渲染，并由**独立 scissor 批次**裁到门框矩形内；`terrainBox` 为 y[-63.9,-56.9]，与门框 y[-59.9,-56.9] **上沿重合**，超出门口的部分被裁掉 |
| 跨维度**画面对齐** | ✅ | 高度场改「中位数居中 + 门竖直中心偏移」，`baseY` 与 `heights` 同源，不再有两次采样错位 |
| 门框方块建门 | ✅（目标端仍是临时值） | 门框方块 + 连接器采集两个对角角点 → 校验竖直矩形 → 建 `PortalLink`；门 B 目前是同维度沿法向偏移 8 格的世界门 |
| 创造栏与配方 | ✅ | `aeroportal:main` 创造页含门框与连接器；两者各有 shaped 配方 |
| 传送反馈 | ✅ | 服务端下发 `SoundEvents.PORTAL_TRAVEL` 与 `ParticleTypes.PORTAL`，不新增客户端类、不新增 S2C 包 |
| F3 调试叠加层 | ✅ | 5 行运行时计数：synced 门数、本帧门数、重入帧、scissor 矩形、跨维度帧与 `terrainBox` |
| 船载绑定（Sable 子层级） | ⚠️ 仅探测桩 | `compat/SableCompat` 反射探测 Sable/Veil 类是否在场；`poseOfSubLevel` 恒返回 empty，子层级仍按恒等姿态降级 |
| 性能优化 | ⬜ 未做 | 每帧仍完整重入一次 `renderLevel`；`maxVisiblePortals` / `nestedRenderDepth` 已接进渲染路径，但没有距离分级、没有可见性缓存 |

测试源集当前共 **21 个测试类 / 152 个 `@Test`**，其中 **4 个是 `@Disabled`**，全部集中在
`RenderMathPropertyTest`，每条都注明了"实测不成立"的具体原因，不是漏跑。分布：命令解析 23
（`CommandParseExtendedTest` 的 19 条含坐标/维度解析、短码与前缀歧义、参数拒绝）、变换与旋转 17、
几何边界 14、跨越检测 15、跨维度地形映射 7、屏幕包围盒 4、虚拟相机 4、斜裁剪 3、冷却 3、
序列化 2、payload 编解码 11、跨维度门闸 4、Sable 兼容 4、门对持久化 8、客户端订阅 6、
渲染器 12、渲染数学 15（含那 4 个 `@Disabled`）。

清点之后工作区里又出现了一个**尚未提交**的测试类（`SetTargetParseTest`，13 个 `@Test`，
对应"指定门 B 目标"的新命令解析）；等它落盘，数字会变成 22 / 165。这也是为什么下面这段话强调
"静态清点只是快照"。

这些数字是对 `src/test` 源码的静态清点（清点时仓库里还有其他改动在新增测试，所以它只是一个
时刻快照，不是长期不变的指标）；构建与 CI 结果以远程构建机为准，本机不跑 Gradle 任务
（并发构建会互相踩），所以本文档不声称「已编译 / 已全部通过」。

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

# 2. 服务端端到端（真实服务端 + 结构模板，5 个用例）
./gradlew runGameTestServer

# 3. 真实客户端渲染（需要 Xvfb + Mesa 软光栅）
./gradlew runGameTestServer                 # 先造世界
xvfb-run -a -s "-screen 0 1280x720x24" \
  ./gradlew runClient -PquickPlay=smoke
```

跑第 2、3 步之前先删 `run/world/session.lock`（GameTest 目录残留会让服务器直接起不来，
见 PITFALLS 第 15 条）；本地已经存在世界时测试跑得又快又绿，**不代表在 CI 的全新世界里也一样**
（见 PITFALLS 第 14 条）。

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

门有两条获取途径：调试命令，或者用门框方块自己搭。

**用门框方块建门**（普通玩家路径）：

1. 从创造栏 `aeroportal:main`（或配方）拿**门框方块**与**传送门连接器**；
2. 拿连接器右键点一下门框方块 = 登记角点 A，再右键点对角那块 = 角点 B；
3. 两点必须落在同一个竖直平面上（同时沿 X 与 Z 错开会被拒绝），围出的矩形需在
   1–21 宽 / 2–21 高之内；成功即建门，并立刻同步给客户端；
4. 潜行右键 = 放弃当前选择（没有 GUI，否则点错一次只能等重启）。

门面矩形取的是门框的**内腔**（`width-2 × height-2`）：门框方块是实心的，门面若覆盖门框本身，
实体就走不过这面墙，跨越检测一次都不会触发 —— 门会变成「看得见但进不去」。

**调试命令**（权限等级 2）：

```sh
/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing]   # 建一对世界门，默认 2×3
/aeroportal list                                            # 列门
/aeroportal remove <uuid>                                   # 删门
```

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

- **门 B 的目标端是临时值。** 用门框方块建门时，门 B 固定沿门法向偏移 8 格、且与门 A 同维度 ——
  玩家还没有「指定另一扇门 / 目标坐标 / 目标维度」的输入通道。整条链路（角点 → 端点 →
  `PortalLink` → 同步）是通的，缺的是目标选择。
- **跨维度只发地形，不发区块。** 客户端拿不到对应维度的 `ClientLevel`，区块 NBT 收下来没有
  消费者，而服务端同步生成区块很慢 —— 所以订阅处理按维度分叉，跨维度跳过区块。
- **地形高度被夹到 ±16 格。** 高度场是 `byte`，以中位数居中后再叠加门竖直中心偏移，
  超过 ±16 的高差会被截断；地形上沿与门框上沿重合，超出门框范围的部分由 scissor 裁掉。
- **透视只对一扇门做。** 门框描边可以多扇（受 `maxVisiblePortals` 限制），但二次渲染只取本维度
  第一扇门；`nestedRenderDepth` 控制「门里看门」能画几层，默认 1。
- **无光影兼容保证。** Iris / Oculus 下斜裁剪面与二次渲染未验证，v1 不承诺。
- **船载门只有探测桩。** `FrameSpace.SubLevel`、`PortalFrameProvider`、`SableCompat` 的接口都在，
  但 `SableCompat.poseOfSubLevel` 恒返回 empty，子层级端点一律按恒等姿态降级成世界门。
- **没有实体镜像。** 跨维度看不到对侧实体，只有地形。
- **性能未调优。** 每帧完整重入一次 `renderLevel`，没有距离分级、没有可见性缓存、没有帧预算。
- **服务端端到端覆盖仍窄。** 5 个 GameTest 覆盖物品穿门、矩形边界、速度模量、冷却与跨维度
  `changeDimension`；**玩家（`LivingEntity`）**过门仍没有端到端覆盖，只有 JUnit 层的冷却与
  跨维度门闸用例。另外跨维度用例依赖显式 `setChunkForced` 让落点区块 ticking（真机由 PORTAL
  票据 + 玩家距离保证），这一点是测试前提，删掉就会重现"查不到实体"的假红。
- **渲染验证依赖软光栅。** CI 用 `LIBGL_ALWAYS_SOFTWARE=1` + Mesa，真实 GPU 驱动下的行为未验证；
  此外软光栅对退化矩阵极敏感（见 PITFALLS 第 10 条），部分保护逻辑是为它写的。
