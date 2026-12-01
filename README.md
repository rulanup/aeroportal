# Aero Portals

最后更新：2026-12-01

面向 **Create Aeronautics** 的船载跨维度透视传送门：门可以挂在 Sable 子层级（飞船）上，
两侧分属不同维度，玩家过门时位置、速度与朝向连续，透过门能看到对侧世界。

> 开发中，未发布。传送、同维度透视、门同步、区块订阅都已跑通；跨维度地形已经画出来，
> 但整片地形落在门框下方约 16 格，画面上还看不见 —— 差的是 Y 对齐，不是数据通路。
> 具体到哪一步、差什么，见下面的状态表。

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
| GameTest | ✅ | 1 个端到端测试通过（物品穿门） |
| 同维度透视 | ✅ | 真实客户端 xvfb 验证，像素断言 inside=555 / outside=0（判据塔 150 块由服务端摆放） |
| 门同步 | ✅ | 服务端创建 → `PortalLinkSyncPayload` → 客户端渲染（synced=3） |
| 区块订阅 | ✅ | 同维度门 25/25 区块往返；跨维度门只发地形、不发区块（客户端没有对应的 `ClientLevel`，区块用不上） |
| 跨维度映射几何 | ✅ | 往返可逆、门面中心互映、深度镜像、列几何的竖直延伸 |
| 跨维度地形渲染 | ⚠️ 链路通、画面不可见 | `crossDimFrames=224`、`terrain=2`、`terrainBox=x[-17,-1] y[-80.9,-74.9] z[6,22]`：地形经 `RemoteTerrainMath` 逆变换后确实提交了渲染，但整片落在门框下方约 16 格 |
| 跨维度**画面对齐** | ⬜ 未完成 | 门 B 的 Y 与高度场采样不是同一时刻的同一值（详见 docs/ARCHITECTURE.md 第 6 节） |
| 船载绑定（Sable SubLevel） | ⬜ 未开始 | 只有数据模型 `FrameSpace.SubLevel`，`WorldFrameProvider` 对子层级返回 empty 并按恒等姿态降级 |
| 性能优化 | ⬜ 未做 | 每帧重入 `renderLevel`，无距离分级、无缓存 |

测试源集当前共 **16 个测试类 / 107 个 `@Test`**；其中 14 个类 / 92 个 `@Test` 已经在 CI 的
Build 工作流里全绿，新增的 `net/PayloadCodecTest`（11 个）与 `teleport/CrossDimensionGateTest`
（4 个）还没有 CI 结果，不算已通过。已验证那 92 个的分布：
命令解析 23（含短码匹配 19）、变换与旋转 17、几何边界 14、跨越检测 15、
跨维度地形映射 7、屏幕包围盒 4、虚拟相机 4、斜裁剪 3、冷却 3、序列化 2。

## 架构

按依赖方向分三层，`portal` 包不 import 任何上层，也几乎不碰 Minecraft 类（只有序列化用到 NBT）：

| 层 | 包 | 职责 |
|---|---|---|
| 纯数学层 | `portal`、`client/*Math`、`client/ObliqueProjection`、`client/PortalScreenBounds` | 门面几何、刚体变换、速度映射、跨维度坐标映射、斜裁剪面、屏幕包围盒。只用 JOML，可在无客户端、无显示环境下单测 |
| 服务端 | `teleport`、`data`、`frame`、`net`（服务端处理） | 门对持久化、每 tick 跨越检测与传送、订阅请求的区块与高度场下发 |
| 客户端 | `client`、`net`（注册） | 门框描边、虚拟相机 + 斜裁剪 + scissor 的二次渲染、外来维度缓存、冒烟断言 harness |

三层的类职责、"为什么这样设计"（为什么不用 stencil、为什么重入 `renderLevel` 要重算
`cullingFrustum`、为什么跨维度绕开 `ClientLevel`）见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)；
跨维度地形的完整链路、为什么跨维度只发地形、以及当前 Y 对齐问题在该文档第 6 节。

踩过的坑按"现象 → 根因 → 修法"记在 [docs/PITFALLS.md](docs/PITFALLS.md)。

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

# 2. 服务端端到端（真实服务端 + 结构模板，物品穿门）
./gradlew runGameTestServer

# 3. 真实客户端渲染（需要 Xvfb + Mesa 软光栅）
./gradlew runGameTestServer                 # 先造世界
xvfb-run -a -s "-screen 0 1280x720x24" \
  ./gradlew runClient -PquickPlay=smoke
```

第 3 步在 CI 里由 **Client (Xvfb)** 工作流（`.github/workflows/client-xvfb.yml`）自动执行：
它先跑 `runGameTestServer` 造世界、复制成 `run/saves/smoke` 并写一份 `options.txt`
（关掉 onboarding、限制渲染距离、30 FPS），再以 `AEROPORTAL_SMOKE=1` 启动客户端。

跨维度演示场景默认不跑。工作流带一个 `workflow_dispatch` 开关 `crossDim`（默认 `false`）：
打开后 `-f crossDim=true` → `-PcrossDim` → `-Daeroportal.crossDimDemo=true`，冒烟里额外建一扇
下界门，用来验证跨维度地形。当前 **Build** 与 **Client (Xvfb)** 两条工作流全绿
（含打开 `crossDim` 的那一次）。

harness（`ClientSmokeHarness`）在第 300 tick 做断言，把结果写进
`run/aeroportal-smoke-success.txt` 或 `-failure.txt`；**工作流只认这两个标记文件，不看退出码**
（`runClient` 超时被杀是常态，退出码不可信）。断言内容：

- 门列表从服务端同步到达（`synced > 0`）；
- scissor 包围盒可用（不是 `fallback` / `rejected`）；
- 重入 `renderLevel` 至少成功一帧，且没有渲染异常；
- **门框矩形内洋红像素 ≥ 20，且框外为 0** —— 洋红塔摆在玩家背后 25 格，主相机看不到、
  镜像相机看得到，所以"框内有、框外无"才说明透视真的在画对侧。

推 `main` 时 `build.yml` 跑 `./gradlew build` + `runGameTestServer`；两条工作流都上传
`build/test-results`、`run/logs`、`run/screenshots` 供事后核对。

单变量排查开关（都只关一件事，便于定位）：

| 开关 | 效果 |
|---|---|
| `-PobliqueOff` | `-Daeroportal.oblique=false`，关斜裁剪面 |
| `-PportalViewOff` | `-Daeroportal.portalView=false`，只画门框、不做透视 |
| `-PcrossDim`（CI 里是 `-f crossDim=true`） | `-Daeroportal.crossDimDemo=true`，冒烟时额外创建一扇跨维度门（默认关，它会触发下界区块同步生成拖慢链路） |

## 用法

门不会自动生成，目前只有调试命令：

```sh
/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing]   # 建一对世界门，默认 2×3，需要权限等级 2
/aeroportal list                                            # 列门
/aeroportal remove <uuid>                                   # 删门
```

配置（`config/aeroportal-common.toml`）：

| 键 | 默认 | 说明 |
|---|---|---|
| `enableCrossDimension` | `true` | 是否允许两侧不同维度的门 |
| `viewRadiusChunks` | `8` | 透视订阅的区块半径（1–32） |
| `maxVisiblePortals` | `4` | 每帧最多渲染几扇门的透视（已定义，渲染路径尚未使用） |
| `nestedRenderDepth` | `1` | 门中门递归层数（已定义，渲染路径尚未使用） |
| `teleportCooldownTicks` | `10` | 同一实体的过门冷却 |

## 已知限制

- **跨维度地形画出来了，但落在门框外。** 高度场经 `RemoteTerrainMath` 逆变换后已经提交渲染
  （`crossDimFrames=224`、`terrainBox` 有值），但整片地形落在门框下方约 16 格，画面上看不见。
  根因是门 B 的 Y 与高度场采样不是同一时刻的同一值（见 ARCHITECTURE 第 6 节），不是数据通路问题。
- **跨维度只发地形，不发区块。** 客户端拿不到对应维度的 `ClientLevel`，区块 NBT 收下来没有
  消费者，而服务端同步生成区块很慢 —— 所以订阅处理按维度分叉，跨维度跳过区块。
- **只渲染一扇门的透视。** 每帧取列表里第一扇同维度门做重入渲染，`maxVisiblePortals` 与
  `nestedRenderDepth` 两个配置项还没有接进渲染路径。
- **无光影兼容保证。** Iris / Oculus 下斜裁剪面与二次渲染未验证，v1 不承诺。
- **船载门只有骨架。** `FrameSpace.SubLevel`、`PortalFrameProvider` 的接口预留好了，但没有
  Sable 适配实现；子层级端点一律按恒等姿态降级成世界门。
- **没有实体镜像。** 跨维度看不到对侧实体，只有地形。
- **性能未调优。** 每帧完整重入一次 `renderLevel`，没有距离分级、没有可见性缓存、没有帧预算。
- **GameTest 只有一个**（物品穿门），玩家过门、跨维度 `changeDimension` 都没有端到端覆盖。
- **渲染验证依赖软光栅。** CI 用 `LIBGL_ALWAYS_SOFTWARE=1` + Mesa，真实 GPU 驱动下的行为未验证；
  此外软光栅对退化矩阵极敏感（见 PITFALLS 第 10 条），部分保护逻辑是为它写的。