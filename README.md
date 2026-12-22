# Aero Portals

最后更新：2026-12-22（分支 `fix/prediction-crossing-20261203` @ `e88be35`）

面向 **Create Aeronautics** 的船载跨维度透视传送门：门可以挂在 Sable 子层级（飞船）上，
两侧分属不同维度，玩家过门时位置、速度与朝向连续，透过门能看到对侧世界。

> 开发中，未发布。传送（含客户端预测与水平门）、同维度与跨维度透视、远端区块/实体同步、
> 隔门操作、门同步都已在真实客户端/真实服务端里跑通；在此之上又接入了 Create 动能跨门传输、
> Create 井道与跨门升降机、门框 V2 和空间锚定器 V3（含 YSM 握持适配）。
>
> **Sable 接入已经真实完成，不再有推测成分。** 依赖官方兼容库 `sable-companion`（jarJar 打包），
> 直接对着真实签名编译，不再靠反射猜类名：真实姿态读取、船载建门入口、局部坐标穿越判定、
> 参考系速度继承四条链都在代码里接好了，装有 Sable 1.2.2 的 GameTest 套件也已跑绿（见状态表）。
> **但「真实装 Sable 的手动端到端」仍未验证** —— 建船 → 船上建门 → 开船过门这三步只能在带
> Sable 的整合包里手动做，见下面的状态表与已知限制。

## 项目信息

| 项 | 值 |
|---|---|
| Minecraft | 1.21.1 |
| NeoForge | 21.1.249 |
| Java | 21（Gradle toolchain） |
| Gradle | 9.2.1（仓库自带 wrapper） |
| 构建插件 | `net.neoforged.moddev` 2.0.144 |
| mod id / 版本 | `aeroportal` / 0.1.2 |

## 当前状态

只列**有证据**的项。没有跑过的能力（哪怕代码写完了）一律按未验证处理。
证据口径：提交信息里声明的验证结果按其声明记录；2026-12-22 新增的代码（门框 V2、
Create 升降机、锚定器 V3）提交信息未附验证声明的，标 ⚠️ 并注明以哪份文档/脚本为准。

| 能力 | 状态 | 证据 |
|---|---|---|
| 传送核心 | ✅ | 移动参考系速度继承、双向一致性、冷却，含旋转/垂直门的刚性与边界用例；客户端扫掠预测 v3（有界恢复、异步确认、witness 超时恢复，2026-12-03）；水平（地板）门改为服务端权威直通，入射速度用采样位置差、保留动量，门下挖空 2 格的冷世界 GameTest 回退旧实现必红、新实现绿（`49e1043`）；混合朝向门对有相机横滚（0.4 秒指数回正，可配置关闭） |
| GameTest | ✅ | 静态清点（2026-12-22）：`src/main` 147 个 `@GameTest` + `src/createCompat` 13 个。最近的整套绿灯声明：2026-12-06 冷世界 137/137 required、装 Sable 1.2.2 时 141/141 required（2 个既有 optional 物理用例失败、与本项目无关）；2026-12-07 `test` / `runGameTestServer` / `runGameTestServer -PsableMod` / `build` 全绿（`f485a5f`）。覆盖面已含真实 `ServerPlayer` 水平门穿越（坑底静置、抛物线、向上飞穿、门下挖空）、跨维度 `changeDimension`、隔门操作、远端实体同步、Create 动能与升降机。跨维度用例仍靠**内存 region ticket** + 探针实体先证明区块 entity-ticking，**不用 `setChunkForced`**（会落盘让下次运行变热世界假绿，见 PITFALLS 第 17 条） |
| 同维度透视 | ✅ | 真实客户端 xvfb 验证，像素断言 inside/outside 以工作流上传的标记文件为准；门中门递归默认深度 4，低 FPS 时自适应降级（`adaptiveRecursionMinFps` 默认 8，最低降至 1 层） |
| 跨维度远端渲染 | ✅ | 不再只是高度场地形：远端区块流式同步（含超出客户端视距的门对）、远端群系染色、目标维度光照贴图隔离、远端方块增量更新（2026-12-03~04）；跨维度加载屏有 40 tick 抑制窗口（纯状态机，JUnit 覆盖） |
| 远端实体同步 | ✅ | 跨维/远距实体（含玩家）同步与门内渲染，含暂停与旋转状态同步、移除与心跳（2026-12-05，`RemoteEntityStreamGameTest`） |
| 隔门操作 | ✅ | 隔门拾取/放置/挖掘、裂纹可见性、`Item#useOn` 与桶、工具、骨粉、副手回退、跨维度开箱，含幂等与中断清理的 GameTest（2026-12-04~05） |
| 跨门碰撞 | ✅ | 目标侧碰撞盒投影回门内侧（`eb7a619`），碰撞热路径有零分配快速路径与重入守卫（`86efdcd`） |
| 门同步 / 区块订阅 | ✅ | 服务端创建 → `PortalLinkSyncPayload` → 客户端渲染；远端订阅按玩家公平分配流式预算 |
| 建门（空间锚定器 V3） | ✅ 代码 / ⚠️ 以操作指南为准 | 六种模式（三点建门、两点拉框、门框配对、移动入口、复制单向入口、拆除入口）、选点预览与吸附、撤销、服务端校验、门对编辑、动态模型与回归测试（2026-12-22，`e88be35`）；操作说明见 `art/spatial_anchor/v3/操作指南.md`。自由点任意平面建门已包含在内，不再是「未进游戏验证」状态 |
| YSM 握持适配 | ✅ | 真实客户端对照 Yes Steve Model 2.6.5：四套模型分别实测第一/第三人称、左右手、双持换手、行走/奔跑/跳跃/潜行、使用物品及六步建门；自适应握持不链接混淆类、无硬依赖。记录与边界见 `art/spatial_anchor/v3/YSM.md` |
| 门框 V2 | ✅ 代码 / ⚠️ 以美术工程为准 | 门框连接模型、晶体光效与穿越脉冲（2026-12-22，`e81eb0d`），可编辑美术工程与校验脚本在 `art/portal_frame/` |
| Create 动能跨门 | ✅ | 同维度世界门两侧传动轴按刚性联轴器耦合（±1 倍率、同一 KineticNetwork，应力/过载走 Create 原生逻辑），2026-12-07 已实现，见 [docs/CREATE-KINETICS.md](docs/CREATE-KINETICS.md)；Create 为可选编译依赖，`libs/` 无 Create jar 时 bridge 包整体不参与编译、主 mod 照常构建 |
| Create 井道 / 跨门升降机 | ✅ 代码 / ⚠️ 以验证脚本为准 | 井道传送门（居中孔径裁剪、Flywheel 模型迁移，2026-12-11）与跨维度/串联井道升降机（乘客交接、井道续票、多门楼层、跨维红石呼叫，2026-12-22）；搭建与复现测试见 [docs/CREATE-LIFT.md](docs/CREATE-LIFT.md)，`scripts/verify-create-lift.gradle` 先跑全部 GameTest 再跑隐藏窗口的客户端乘梯验证 |
| Immersive Portals 委托 | ✅ | 装有 IP 时可把透视渲染、穿门预测、服务端传送与跨门碰撞委托给 IP 的传送门实体（`delegateToImmersivePortals` 默认开），本项目只保留建门/拆门规则与 Sable 钩子；关闭或未装 IP 时走原生管线 |
| **船载建门入口** | ✅（代码） | 建门时先问 Sable「这个位置属于哪个子层级」；属于就换算成**局部坐标**存 `PortalEndpoint.onSubLevel`，拿不到姿态才退回世界坐标。在船上建的门因此会变成真正的子层级端点，而不是一扇记在 plot 极远坐标上的世界门（锚定器 V3 同样按子层级局部坐标保存） |
| 创造栏与配方 | ✅ | `aeroportal:main` 创造页含门框与连接器；两者各有 shaped 配方 |
| 传送反馈 | ✅ | 过门粒子反馈默认开；原版传送音效与门面持续粒子默认关（`playTeleportSound` / `portalFaceParticles`），避免破坏沉浸感与遮挡透视 |
| F3 调试叠加层 | ✅ | 运行时计数：synced 门数、本帧门数、重入帧、scissor 矩形、跨维度帧与 `terrainBox`；另有可选的渲染诊断日志（`debugRenderLog`，限频 1 次/秒）与遍历事件日志（逐 tick 采样相单独限流，不再饿死服务端阶段日志，`6f29500`） |
| 船载绑定（Sable 子层级） | ✅ 代码 + GameTest / ⚠️ 手动端到端未验证 | **真实姿态**：`SableCompat` 编译期依赖官方 `sable-companion`，`poseOfSubLevel` 走 `SubLevelAccess#logicalPose()` 并用 `Pose.fromRotatedAbout` 折掉 `rotationPoint`。**局部坐标穿越判定**：两个采样点各自投影回它自己那一 tick 的门参考系再求交。装 Sable 1.2.2 的 GameTest 套件 141/141 required 已跑绿（2026-12-06）。缺的仍是真机手动验收：建船 → 船上建门 → 开船过门 |
| Sable 依赖 | ✅ | `jarJar(api('dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0'))`，与 Sable 本体 1.2.2 成对维护（companion 降版会让 Sable 1.2.2 的 `[1.6.0,)` 约束不满足、船载门整体降级）；maven 用 `exclusiveContent` 只放行这一个 group。`-PsableMod` 把 Sable 本体装进 `run/mods` 供 GameTest/客户端验证 |
| 性能 | ⚠️ 部分优化 / 无实测数字 | 已有：跨门碰撞零分配快速路径、递归深度自适应降级、远端流式预算公平分配、遍历日志限流。仍无：距离分级、可见性缓存、帧预算；透视仍是逐扇重入 `renderLevel`。所有性能数字仍是代价模型、没有实测，见 [docs/PERFORMANCE.md](docs/PERFORMANCE.md) |

测试规模（静态清点，2026-12-22）：`src/test` 共 **132 个测试文件 / 1052 个 `@Test`**
（另有 5 个 `@ParameterizedTest`，3 个 `@Disabled` 仍集中在 `RenderMathPropertyTest`，
每条都注明了"实测不成立"的具体原因，不是漏跑）；`@GameTest` 共 **160 个**
（`src/main` 147 + `src/createCompat` 13，后者需要 `libs/` 里有 Create jar 才参与编译）。

最近的整套绿灯声明是 2026-12-06 的 973 个单测零失败（3 skipped）与
2026-12-07 的 `test` / GameTest / Sable GameTest / `build` 全绿；此后新增的
Create 井道、升降机、门框 V2、锚定器 V3 代码未在提交信息中附整套验证声明，
本文档不替它们声称「已全部通过」——升降机以 `scripts/verify-create-lift.gradle`
的复现流程为准。构建与 CI 结果以远程构建机为准，本机不跑 Gradle 任务
（并发构建会互相踩）。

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

产物 `build/libs/aeroportal-0.1.2.jar`，拖进客户端 `mods/` 即可启动。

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

# 2. 服务端端到端（真实服务端 + 结构模板；装 Sable 本体再加 -PsableMod）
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

建门工具是**空间锚定器**（`aeroportal:portal_connector`，创造栏 `aeroportal:main`
或配方获取）。拿起后屏幕上方会显示模式、吸附精度、尺寸、下一步和进度；
只想建一对门时无需打开设置。完整操作说明见
[art/spatial_anchor/v3/操作指南.md](<art/spatial_anchor/v3/操作指南.md>)，
下面是摘要。

**第一次建门**（默认「三点建门」模式）：

1. 对着方块表面或空中右键，青色角标记录 A 门起点；
2. 沿想要的底边移动准星，看着上方宽度读数，右键确认；
3. 从底边向上或向侧面移动：金色参考平面定垂直方向，紫色半透明矩形是候选门面，右键锁定 A 门；
4. 走到出口位置（可以前往其他维度），右键选择 B 门起点；
5. 沿出口第一条边瞄准，只需确定方向，长度自动与 A 门一致，右键锁定；
6. 沿金色圆环选择出口朝向，检查矩形和箭头，右键完成。服务器确认后晶体聚能、
   三灯青蓝扫描，机械爪回弹。

倾斜或水平门也是同样的顺序：宽边方向和上沿方向决定法向，面内箭头指向上沿，
中心箭头指向门面正面。底边选反时左键退一步再定方向。

**手势总表**（手持锚定器）：

| 手势 | 作用 |
|---|---|
| 右键 | 确认当前候选或编辑操作（长按不会连放多个点） |
| 左键 | 撤销最近一个有效步骤，或取消正在预览的编辑；可连续撤销到 A 门起点 |
| 潜行 + 左键 | 打开吸附面板（网格、空中距离，也可二次确认清空草稿） |
| 潜行 + 右键 | 循环切换模式 |
| 交换主副手 | 已保存步骤随物品移动；双持时编辑主手，交换后编辑另一把 |

编辑时即便没有选点也不会用锚定器攻击或挖掘；已生成的门通过拆除模式处理，
不会因误按撤销被删除。未完成的选点随物品保留，切换模式时草稿保留、可切回。

**六种模式**（潜行 + 右键循环切换）：

| 模式 | 用法 |
|---|---|
| 三点建门 | 默认模式。每侧依次确定起点、宽边和上沿 |
| 两点拉框 | 从方块或朝向锁定平面后选对角点；第二扇门沿用第一扇的长宽 |
| 门框配对 | 每侧在两个对角门框方块上各点一次；闭合黑曜石框每侧点一次即可；尺寸必须一致 |
| 移动入口 | 右键抓住本人创建的静态入口，沿面向视线的约束平面移动；左键取消，只在确认时写入 |
| 复制单向入口 | 选中入口再对目标位置右键；副本通往原出口，不改变原门的返程 |
| 拆除入口 | 对准同一入口连续确认两次，只拆当前方向；反向入口另行选中确认 |

移动、复制和拆除需要所有者或管理员权限；旧存档中没有所有者记录的入口保留原链接，
编辑需管理员权限。

**吸附与提示**：默认半格吸附，可选自由定位、每格 1–10 等分、16/32/64 等分
（设置只影响本地瞄准）；未命中方块时空中距离可调 2–32 格。普通建门边长
0.5–32 格，射线最长 64 格；贴合整格实心墙时界面提示「贴墙 +0.5」，采用相邻
空气层的中心，避免门面被整层墙遮住。紫晶色为当前候选、青蓝色为已确认几何、
金色表示方向或约束、红色表示无法提交；重复或无效点击不清除已有步骤。

**在船上建门**：同一侧的点需在同一维度、同一支撑坐标系中；移动甲板（Sable
子层级）按局部坐标保存，暂时无法解析结构时等它重新可用。未完成一侧就跨维度，
可以返回原维度继续，或左键撤销。**为什么必须换算成局部坐标**：Sable 把子层级
方块放在 plot 网格的极远坐标里，玩家点出来的 `BlockPos` 就是 plot 坐标，
直接当局部坐标存会变成几百万的荒谬值（PITFALLS 第 20 条）。

**Create 升降机**：静止水平门可以串联 Create 电梯井道（跨维度、串联多段、
跨维红石呼叫），搭建与限制见 [docs/CREATE-LIFT.md](docs/CREATE-LIFT.md)；
移动的船载门、竖直门和偏离网格的门不参与电梯路径计算。

**调试命令**（权限等级 2）：

```sh
/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]  # 建一对世界门，默认 2×3
/aeroportal list                                            # 列门（跨维度门带 *cross* 标记）
/aeroportal remove                                          # 拆准星指向（其次脚下最近）的门，只解绑
/aeroportal remove cascade                                  # 同上，但对侧记录一起删
/aeroportal remove <短码或前缀> [cascade|unbind]            # 按短码删；默认整组双向一起删
/aeroportal clear [半径]                                    # 按半径清场；不给半径清整个当前维度
/aeroportal settarget <短码> <dimension> [x y z]             # 改门 B 的维度（可选同时改坐标）
/aeroportal debug dump                                      # 客户端单帧渲染诊断快照
```

配置（`config/aeroportal-common.toml`）：

| 键 | 默认 | 说明 |
|---|---|---|
| `enableCrossDimension` | `true` | 是否允许两侧不同维度的门（同维度传送不受影响） |
| `viewRadiusChunks` | `8` | 透视订阅的区块半径（1–32） |
| `maxVisiblePortals` | `4` | 每帧最多处理几扇门（上限 32） |
| `nestedRenderDepth` | `4` | 门中门递归层数（0–5；0 等于只画门框、不做透视） |
| `adaptiveRecursionMinFps` | `8` | 低于该 FPS 时递归深度自适应降级（0–240；0 关闭降级） |
| `teleportCooldownTicks` | `10` | 同一实体的过门冷却（1–200） |
| `portalFaceParticles` | `false` | 门面持续粒子（会遮挡透视，默认关） |
| `playTeleportSound` | `false` | 过门时播放原版传送音效（默认关） |
| `enableCameraRoll` | `true` | 穿门相机横滚 |
| `debugRenderLog` | `false` | 渲染诊断日志（限频 1 次/秒写盘） |
| `delegateToImmersivePortals` | `true` | 装有 Immersive Portals 时把渲染/预测/传送/碰撞委托给 IP |

F3 打开调试屏后左上角会多出 5 行绿色计数（`PortalDebugOverlay`），排查渲染问题时不用再翻日志
猜帧数：`synced` / `portals this frame` / `reentrant frames` / `scissor` /
`cross-dim frames` + `terrain box`。

## 已知限制

- **真实装 Sable 的端到端仍未验证。** 建船 → 在船上建门 → 开船过门这三步需要带 Sable 的整合包，
  本仓库与 CI 都跑不了。也就是说：`sable-companion` 的**签名**是编译期核对的（真实 API，不是反射猜的），
  但「在真机上姿态读数对不对、门是不是真的跟着船走、过门有没有把速度算对」全部属于**未验证**。
  缺什么：一次手动验收，以及 `SableCompat` 子层级枚举在真实载具数量下的开销实测。
- **`SableCompat` 子层级枚举仍是已知性能风险。** Sable 没有「按 UUID 查子层级」的入口，只有
  `getContaining(位置)` 与 `getAllIntersecting(包围盒)`；而我们的模型以 UUID 为键（门对要跨维度、
  跨会话持久化）。现在已改为「声明关注范围时只枚举这些范围、无人声明时每 10 tick 全量回扫」
  并按扫描代次回收索引，但载具数量上百或 `getAllIntersecting` 内部不是线性扫描时，
  回扫仍是固定开销。真要做对得让上游提供按 id 查询。
  代价模型见 [docs/PERFORMANCE.md](docs/PERFORMANCE.md) 第 1 节（其 1.6 节描述的并行改动
  现已落地，该节状态待同步）；**那里没有实测数字**。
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
- **透视是逐扇重入的，代价与门数成正比。** 每扇可见门各做一次完整的 `renderLevel` 重入，
  扇数上限由 `maxVisiblePortals`（默认 4）控制；`nestedRenderDepth` 控制「门里看门」能画几层，
  默认 4，低 FPS 时自适应降级。没有距离分级、没有可见性缓存。
- **无光影兼容保证。** Iris / Oculus 下斜裁剪面与二次渲染未验证，v1 不承诺。
- **真实玩家视角只部分验证。** 锚定器 V3 与 YSM 握持已在真实客户端实测（六步建门、双持、
  行走/奔跑/跳跃等，见 `art/spatial_anchor/v3/YSM.md`）；但透视画面的自动证据仍主要来自
  无头 harness 的像素断言，真人走位、贴面、同屏多门、门框被地形或实体遮挡下的观感
  没有系统验收。骑乘载具过门也没有端到端覆盖。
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
