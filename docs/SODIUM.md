# AeroPortal 的 Sodium 客户端渲染

本文针对 Minecraft 1.21.1、Java 21、NeoForge 21.1.x。开发构建使用 21.1.249。实机记录按具体模组版本区分。测试世界、截图、日志与恢复包见本机交付目录 `build/releases/Sodium-Compat-V1/`。

## 版本选择

| 客户端 | 版本门控 | 依赖依据 |
| --- | --- | --- |
| 无 Sodium | 沿用原版地形和区段列表 | 服务端也无需 Sodium |
| [Sodium 0.6.13](https://modrinth.com/mod/sodium/version/Pb3OXVqC) | LEGACY | NeoForge ≥ 21.1.82。测试配套 Sable 1.2.2、Veil 4.0.0 |
| [Sodium 0.8.12](https://modrinth.com/mod/sodium/version/S3DUMfBo) | MODERN | NeoForge ≥ 21.1.82。测试配套 Sable 2.0.5、Veil 4.3.2 |
| [Sodium 0.8.14](https://modrinth.com/mod/sodium/version/EC6PqiQw) | 未启用内部接口 | JAR 声明 NeoForge ≥ 21.1.262，排斥 Veil < 4.3.3 |
| [Sodium 0.8.15](https://modrinth.com/mod/sodium/version/npJ9iftz) | 未启用内部接口 | JAR 声明 NeoForge ≥ 21.1.262，排斥 Veil < 4.5.3。当前项目及两套内嵌 Veil 组合均不满足 |
| 其他版本 | UNKNOWN | 记录版本告警，跳过专用 Mixin 和同维度原生重入。仅尝试已有远端数据路径，画面无保证 |

两套正式版的模组 ID 均为 `sodium`。不要与 Embeddium 同装。Sable 2.0.5 排斥低于 `0.8.12-alpha.2+mc1.21.1` 的 Sodium。Aeronautics 1.3.1 依赖 Sable 2.x，1.2.1 可配 Sable 1.2.2。安装 Sable 时使用它随包提供的 Veil，避免重复放置不同版本。

### 本机测试边界

正式客户端使用 NeoForge 21.1.230，在独立实例加载实际 JAR。构建、GameTest 和独立服使用 21.1.249。Sable 1.2.2 与 Create 6.0.10 的 NeoForge 下限是 21.1.219，Sable 2.0.5 与 Aeronautics 1.3.1 的下限是 21.1.228。选择组合时遵守所有模组的版本要求。

- 0.8.12 覆盖同维、跨维、远距、裁剪、递归和多门画面，也在 Create 升降机、Sable 2.0.5、Aeronautics 1.3.1 和 YSM 2.6.5 的若干组合上运行。0.6.13 覆盖普通透视、真实 Sable 1.2.2 飞船和 Create 同维电梯。各次运行的组合与功能按交付目录中的兼容表区分。
- Intel UHD Graphics 驱动 32.0.101.5542 在原版与 Sodium 组合中都会报告 Veil 的 `veil:light/indirect_sphere` 计算着色器编译失败，错误指向 GLSL 的 `readonly`。本机仍可看到门面、框架和飞船。不要据此推断 Veil 的全部光照效果正常。
- 本机 Iris 1.8.14-beta.1 文件名标注 1.21.1，但其模组元数据要求 Minecraft `[1.21,1.21.1)`。没有改写其版本范围，也没有对光影包或 Embeddium 运行效果作保证。
- 预览门与服务端穿越分别验收。低帧率和高速运动会增加服务端判定与帧内插值分离的风险。定位此类问题时同时保存两端日志，核对服务端确认、拒绝与回退，不能只看相机是否短暂出现在出口。

## 构建与装载

- 使用项目 Wrapper。Gradle 的 `sodiumApi` 配置只解析 Modrinth 版本 ID `Pb3OXVqC`，不传递它的依赖。编译前在构建目录读取该 NeoForge 包内附的 Renderer API 接口。两个 JAR 都仅用于 `compileOnly`。
- 离线开发可用 `-PsodiumCompileJar=<本机 0.6.13 NeoForge JAR>` 指定同一文件。该包 SHA-256 为 `7acd7af2ef75ec883a6872c17494ead65e38025151eb08a1d60e36d34377f403`。0.8.12 的类位于内嵌 mod JAR，不能把外层文件直接替换为编译接口。
- 0.1.3 完整发行构建同时要求本地 Mekanism 10.7.19.85，以及 `libs/create-1.21.1-6.0.10.jar` 与 `libs/create-jij/` 中的配套依赖。继续使用项目原有的 Sable Companion 1.6.0 库。
- `aeroportal.sodium.mixins.json` 只列 client 目标。插件先检查物理端，再从 NeoForge 加载清单读取版本。版本判断不引用渲染类。只有核对过的版本进入原生实现。正式 JAR 内不包含 Sodium、Fabric Renderer API、Create、Sable 本体、Veil、YSM 或实机采样程序。

## 调用链与冲突

1. 原版 `LevelRenderer.renderLevel` 依次设置视锥、准备地形、提交各层并触发 NeoForge 的 `RenderLevelStageEvent`。两个 Sodium 版本在 `mixin/core/render/world/LevelRendererMixin` 覆写 `setupRender` 和 `renderSectionLayer`，把原版 ViewArea 的分配距离改为零。原来针对 `ClientHooks.dispatchRenderStage` 的方法内注入在此处会触发 InvalidInjectionException。
2. Sodium 的 `drawChunkLayer` 结束后由 `NeoForgeLevelRenderHooks.runChunkLayerEvents` 调用同一个 NeoForge 事件。AeroPortal 在 HIGHEST 优先级完成短时穿越地形补画，在普通优先级的 `AFTER_TRANSLUCENT_BLOCKS` 合成门面。该版本通过事件取得相机、矩阵和视锥，没有依赖 Fabric 的 WorldRenderContext。
3. 主视角的 `SodiumWorldRenderer.setupTerrain` 负责处理区块事件、调度网格构建、上传、排序触发和缓存。门内同维视角沿用原来的离屏 `renderLevel`，用标准投影收集区段，用斜投影画出出口正面的几何。临时列表按虚拟眼位排序，从当前管理器读取已上传网格，不改变区段的主相机可见帧号。实体包围盒只在门内用虚拟视锥检测。
4. 已构建的区段也可能在玩家背后等待更新。门内只记录可见、有待建任务的坐标，管理器每帧最多保留 128 个提示。下次正常 `updateChunks` 最多补入 16 个，重新检查区段存活、任务类型、运行状态和队列重复。实际线程、上传和任务预算仍归 Sodium。没有强制加载世界区块。
5. 0.6.13 的 `ChunkRenderList` 接收区段，0.8.12 改为索引和标志。后者还按 RenderRegion 缓存绘制批次，里面有依赖眼位的面掩码。离屏绘制使用可清空的独立 MultiDrawBatch，复用主世界已上传的顶点和索引。半透明区段沿用后向遍历，区段内部的动态透明索引仍由 Sodium 主相机管理。多层相交玻璃的逐像素排序不作保证。
6. Sodium 的 `ChunkBuilderMeshingTask` 通过 `BlockRenderer.renderModel` 和 `bufferQuad` 编码模型，绕过原版区段编译器。工作线程只查不可变门洞快照和 LevelSlice 的维度。截面裁剪在光照求值后、透明收集和顶点压缩前完成，按边插值纹理、颜色、环境光遮蔽和光照。动态方块实体仍由既有每视角策略处理。
7. 远距离同维出口和跨维出口继续使用服务端流式区块、独立地形网格和远端实体。跨维分支使用目标维度的雾和光照，避免重入源世界。1.21.1 的 ClientLevel.hasChunk 恒为真，读取本地地形前需用 ClientChunkCache.getChunkNow 检查实际驻留。已有网格的区段跳过补画，空区段也有所有权。
8. 每帧共享原有的六次网格烘焙预算。缓存键区分维度、区块和垂直窗口，失效、显式卸载和闲置清理同时释放对应缓冲。Sodium 路径对远端不透明和镂空层使用原版 BLOCK 格式的静态顶点缓冲，单独限制为 96 MiB。超出预算时仍可按原始顶点回放。透明层保留动态排序。跨维远端层延续原有模型覆盖范围。
9. 传送门 FBO 沿用按深度复用、带深度附件的同分辨率池。父视角在首次分配或缩放目标前保存读写 FBO 和视口。每个合成阶段共享状态快照，复用 GlStateManager 的状态缓存读取混合、深度、颜色、剔除和纹理信息。嵌套退出时恢复父级列表、矩阵、相机、雾、灯光、纹理、着色器、模板测试和裁剪。资源重载、客户端卸载世界和断线时释放目标与网格。可用 `-Daeroportal.renderDiagnostics=true` 临时采集额外 GL 读数。
10. 船上门的几何和发光边框在 Sodium 客户端优先使用 Sable Companion 的 ClientSubLevelAccess.renderPose()，按地块和 UUID 核对同一艘船。缺失时回到既有严格姿态解析。传送预测、碰撞、速度继承及服务端逻辑使用既有逻辑姿态。
11. 远端顶点回放按整个可见区域分层。不透明层和镂空层提交完成后，才把玻璃交给同一缓冲排序。这样前一个区块的玻璃能混合其后方其他区块的颜色。未装 Sodium 时仍使用原有 CPU 网格和原版缓冲。远端快照只有地形和原协议提供的实体，`RemoteBlockView.getBlockEntity` 返回空。需要方块实体专用绘制器的箱子能在本地同维视角绘制，但超出本地驻留范围或跨维时没有相应的远端绘制器。
12. 额外安装 [EntityCulling](https://github.com/tr7zw/EntityCulling) 1.10.5 时，后台遮挡任务和主相机共享的结果会隐藏门内的盔甲架和箱子。动态白名单由后台任务读取，无法区分当前绘制视角。因此只在已核对的两个 Sodium 版本同时装有 EntityCulling 1.10.5 时，对该模组添加到 Entity 和 BlockEntity 的 `isCulled()`、`setOutOfCamera(boolean)` 做条件处理。只在渲染线程内的门视角忽略主相机遮挡，并保留主视角的出镜标志。未改全局开关、后台任务、白名单或实体超时。仅参考接口和实机调用结果，未引入该项目的代码或二进制。

### 首次区段构建期间的更新

十对门同时创建时，位于 X = 32 区块边界的门框有时只显示左半边。客户端已收到右侧 11 个方块，区段也在主视角可见集里。真实时间线显示，第一次任务在更新前取了区块快照，更新到达时任务已经提交而尚未上传。两版 Sodium 的 `RenderSectionManager.scheduleRebuild` 都会使切片缓存失效，但默认只给 `isBuilt()` 为真的区段登记重建。这时把最早的快照上传后，后续方块变化没有留下重建请求。

现有 `SectionJobsMixin` 只调整此方法内的登记条件。已提交过任务、尚无任何上传记录且仍未释放的区段也可接受更新。判据依据两份发行包的 `getLastSubmittedFrame()`、`getLastUploadFrame()` 初始值 −1。没有改写任何区段的构建状态。主视角、门内视角和没有激活门的区域均可能收到这段时间内的方块更新，因此这个判据不依赖门列表同步的先后。此前没有提交的区段仍走原来的首次构建。

同一区段的多个请求仍由 Sodium 按原优先级合并。两个版本都会避开已经运行的任务，收到首个结果后再使用新快照。没有额外的区块票据、任务线程、轮询表或每帧重建。只有已核对的 0.6.13 和 0.8.12 版本装载这处改动。见交付包中的 `reports/FIRST-MESH.md`、`reports/section-targets.json`，以及 [0.6.13 的重建入口](https://github.com/CaffeineMC/sodium/blob/8672650501117e72f5a809867092378fb5bc908a/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.java#L593-L617)和 [0.8.12 的重建入口](https://github.com/CaffeineMC/sodium/blob/53306ac4db8f9fae1655c81539ffcd79e4afc4fb/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.java#L788-L806)。

### 从实机采样定位的重复开销

1.21.1 的 `ViewArea.getRenderSectionAt` 会把查询坐标环绕到网格槽位。无 Sodium 时通过这个原版入口定位列，再与该槽的实际原点核对。负坐标及远门都按左闭右开区间判断，以免把环绕命中的另一列当成出口地形。原版遮挡图回调优先复用本次视角已经排好序的区段列表。离开当前层立即清空，缺少快照时仍完整收集。

环境、远端地形和指针拾取曾在同一帧复制多份远端区块表。现在每个有数据的维度只保留一份只读映射，解码、单方块更新、区域清除、保留集剪枝和断开都会使相应快照失效。已发布的映射不会被后来的写操作改动。具体网格仍按区块对象身份和垂直范围复用。视角的详细诊断文本只在读取时格式化。

在 Intel UHD、960 × 540、视距 6 和默认同屏上限 4 下完成了 216 轮常规整帧采样。十对门的六轮等权均值为修改后无 Sodium 91.85 ms、0.8.12 为 13.59 ms。观察下界分别为 48.95 ms 和 2.41 ms。960 个未激活门框在无 Sodium 下比施工前增加约 0.062 ms，正逆序方向相反。无 Sodium 的两组长测完成，Sodium 长测提前停止，最终版未进行 JFR 和追加交叉复测。数据范围和逐轮读数见交付目录 reports/PERFORMANCE.md。

## 维护依据

同一进程打开多个单人世界时，NeoForge 游戏事件总线会继续存在。每次启动服务端都要保留本轮注册的 PortalTeleportService 实例，等待停止事件释放区块票据后注销监听器并清空静态入口。旧监听器留在总线上会用旧门列表清除新世界的推送队列，表现为远端只出现第一批区块。Sable 索引也按逻辑端分别回收，切维时保留同一连接的门列表，退出连接时才清空。

移动结构有两类额外的时序要求。

- 真实 Sable 子层级处于运动中时，单人客户端和集成服务端共享同一个进程。仅在本地服务器存在且端点挂载在子层级上时，V3 预测读取已发布逻辑时刻的姿态副本。每个动作仍使用自己的客户端采样时间。发送前按服务器最近发布的姿态时刻确定采样区间，向前取对应的起点和上一帧姿态，重算交点与映射落点。若刚体不可用，立即撤销新的预测样本，已发布记录继续供服务端检查在途请求。渲染插值不会写入历史，服务端仍独立验证时间跨度、交点、出口和净空。独立客户端继续使用既有的网络路径。
- 升降机站立乘客未必具有原版骑乘关系。客户端拟提交跨门预测时，先询问 Create 兼容层是否已经确认轿厢接触，避免电梯接管后又独立预测反向过门。只有确实由升降机负责的玩家会跳过这次普通预测，不改变碰撞公差。

独立服的静态门还需要处理客户端补 tick。1.21.1 原版时间包与 NeoForge 的 `ClientboundCustomSetTimePayload` 都在客户端调用 `ClientLevel.setGameTime`。校时记录随世界释放，正常加一的本地 tick 不会刷新记录。对于独立连接的两个固定端点，用最近一次校时和经过的实际时间估计服务器进度。客户端补帧超前时，等量修正扫掠两端的时间，不改变时间差、位置、角度和净空。没有有效校时、记录过期、集成服务端或移动端点均不做该校准。服务端的年龄、速度和几何检查保持原值。

### 联机移动门

独立服与客户端的 Sable 逻辑时刻不同。测试中真实网络已建立、门内视角也已绘制，客户端仍可能因为拿插值姿态计算交点而收到 `GEOMETRY` 拒绝。两端运行在同一进程时能直接取服务端记录，远程连接需要单独传输一份相同的逻辑样本。

- `PortalPosePublisher` 只使用刚记录到 `PortalPoseHistory` 的双端姿态。同维度的移动门按玩家到两端有限矩形的最短距离筛选，范围为 48 格。静态门、跨维门、集成服本地连接、旁观者和未协商新通道的连接不接收此包。每名玩家每 tick 最多 1 个 `aeroportal:moving_portal_poses` 包，取最近 16 条有向链接，距离相同时按链接 UUID 排序。没有区块访问、强制加载或独立线程。
- 每包携带维度、服务端世界时间、链接 UUID 和两个逻辑姿态。世界恒等变换可用一个布尔值表示，其余坐标与四元数保留双精度。接收端拒绝重复 ID、超量条目以及无效变换。按原协议的 40 tick 历史窗口管理，并在更换世界或连接时清空。服务器仍按原有时间、位置、净空和速度规则独立核验。
- 客户端取与服务端一致的起点、当前和前一 tick 姿态，重新求交点和落点。渲染仍取 Sable 的帧内插值。新通道沿用可选注册，不改变原扫掠包布局。缺少通道时保留原有联机路径，无法保证旧版本组合的船门无回弹。建议两端使用相同构建。
- 在本机回环连接上测试了两种实际 Sable 的 UDP 同步与移动门穿越。单船到固定出口和两端分别位于不同刚体的路线均取得服务器直接确认。没有把回环结果外推到高延迟、丢包或单个玩家同时靠近大量移动链接的情况。

### 移动出口的第一帧

双船通过独立服同步时，预测器可能已经把眼位映射到目标船，Sable 的插值门面仍在眼前。原有双面透视随即会把来路合成到主画面，短暂遮住刚绘制的出口地形。同一帧分别在 `AFTER_TRANSLUCENT_BLOCKS` 的最高和最低优先级读回主目标，确认了这条路径。曾在距离插值门面 −0.086 格时看到完整的出口平台被入口侧草地覆盖，目标区段此时都已构建并可见。

已验证的 Sodium 版本在预测穿越移动出口时，沿用 `PortalVisibilityGrace` 的 2 tick 和 150 毫秒双重上限，任一到期即结束。只在本地玩家的第一人称主视角，且门对和出口端点相同、投影在门洞内、眼位仍落在插值平面的来路侧、视线朝外时，略过这扇反向门的合成。适用范围与原来免视锥剔除的 1.5 格近门范围一致。回看、第三人称、其他入口、递归视角和固定出口沿用原路径。新穿越、切换世界和服务器位置校正都会清除旧记录。该处理不改变实际位姿、装配结构的网格、服务端校验和主相机区段列表。

两版 Sodium 的双船实测都覆盖了出口船最大目标速度 1.35 和 5.4 格每秒。交付版四次穿越中，0.6.13 的常速路线和 0.8.12 的较快路线命中负距离条件，眼位分别落后插值门面 0.007 和 0.349 格。另两次无需跳过反向门。四组出门的前两帧在门面阶段前后的 PNG 均逐字节相同，服务端直接确认且位置修正为零。详见交付目录中的 `reports/moving-exit.csv`。

### 已知实机边界

0.6.13 与 Sable 1.2.2 的一次独立服单船测试中，出门后第一张截图近处地形不完整，后续画面恢复。后续带区段探针的同版复测均看到完整近处平台，仍保留原始异常帧。另有一次集成服的退出卡在 `ChunkMap.processUnloads`。多次带只读探针的复测及保存后重进未能稳定重现该问题。保留这两项风险，不对所有版本作完整兼容保证。

同版单船的远景边界有另一种短暂窄缝。用实际投影矩阵和游戏内区段表核对，两次出门首帧的候选像素均落在区块 (4, 4)。邻区 (5, 5) 尚未到达，Sodium 没有为 (4, 4) 建立绘制区段，前后合成图像一致。没有为此强制载入邻区。原始读数、分析方法与复现边界见交付目录的 `reports/HORIZON.md`。

施工前的 AeroPortal 在无 Sodium、带 Create 的升降机基线中，也发生过一次乘客脱离后保存停滞，三次线程栈都落在 `ChunkMap.scheduleUnload` 与 `processUnloads`。这一现象和早期 0.6.13 船门关闭时的线程栈相似，现有证据不足以认定两者的根因相同。没有绕过区块的保存就绪检查。

### Create 轿厢与相机过门

站立乘客和座位乘客的实际坐标由现有电梯驱动接管。相机可以早于轿厢中心越过水平门，俯看时会出现乘客或地板被反向画面遮住的情况。受影响的无 Sodium 和 Sodium 客户端共享以下处理。

1. Create 专用的 `LiftCameraMixin` 与 `LiftProjectionMixin` 限定物理客户端、Create 6.0.10 和 Flywheel 1.0.6。前者在 NeoForge 1.21.1 的 `Camera.setup` 返回时读取原生缩放、碰撞和旋转之后的结果。门内相机重入及其父相机恢复不会再次执行映射。其他版本保留诊断。
2. `LiftRiders.carrier` 从实际骑乘关系或接触面确定承载玩家的轿厢。远离水平门时先按门的位置排除，不搜索周围的实体。通过控制器的现有路线、井道高度差和实际轿厢坐标确定当前段，不额外申请区块。同维、静态、两侧已加载的水平门才允许相机跨越。用眼位到相机的线段检查有限门洞，眼位与相机重合时直接检查眼位投影。按竖直方向保持不变的路径旋转姿态，原摄像机仍使用原生第一或第三人称模式。
3. 若相机与轿厢分处门面两侧，目标入口在原同屏预算内优先。主视角的实体阶段只处理穿出门面的轿厢和第三人称的本地乘客。使用这一帧的独立姿态栈，不移动实体，不放宽服务端判据。随后原门面按深度覆盖远侧，远侧仍由原来的斜投影裁剪。第一人称不补画本地玩家。
4. Flywheel 为原来位置的轿厢持有实例，跨门伸出的部分没有独立实例。在 Create 的 `ContraptionEntityRenderer.render` 中，仅当本次调用带有专用的 `ProjectedPose` 时使用 Create 自带的缓冲绘制。其他装配结构和主世界的原生实例继续由 Flywheel 绘制。每个相机准备的补画数据只消费一次，不持有世界或实体引用。
5. 长度为一格的电梯传动带遇到切面时，原先按中点选择井道会留下半段空隙。现在只在真正跨过切面时，向 Create 本身的实例池取另一侧的变换，使用同一纹理滚动偏移。每个同维切面最多一项，端点恰好齐平时为零。池的回收和释放仍由原视觉对象管理。

第一人称和第三人称都使用真实游戏相机。额外录像用例在原来的 5 × 5 门洞外围增加实物门框，保留站立、入座、正反运行、选层和保存重开的断言。跨维测试仍采用原有维度切换和远端画面，不宣称跨维相机已获得相同的提前接管能力。相关签名见交付目录的 `reports/lift-camera-targets.json`。

### 动画资源与参考来源

在两份 Sodium 源码中，`tickVisibleRenders` 都只遍历当前列表的动画精灵并标记活跃。离屏视图安装独立列表后调用它，避免只有门内可见的动画纹理停更。该步骤失败时先恢复父列表再传出异常。

- 对照 [0.6.13 源码](https://github.com/CaffeineMC/sodium/tree/8672650501117e72f5a809867092378fb5bc908a) 和 [0.8.12 源码](https://github.com/CaffeineMC/sodium/tree/53306ac4db8f9fae1655c81539ffcd79e4afc4fb)。两份 NeoForge 发行包均核对 Modrinth SHA-512，实际类名和描述符由 Minecraft MCP 与字节码复核。0.8.12 查的是包内 `net.caffeinemc.sodium-neoforge-0.8.12+mc1.21.1-mod.jar`。
- 参考 [NeoForge 1.21.1 物理端](https://docs.neoforged.net/docs/1.21.1/concepts/sides/) 与[事件优先级](https://docs.neoforged.net/docs/1.21.1/concepts/events/)，并对照 ModDevGradle 生成的 NeoForge 21.1.249 源码。依赖类型以发行包 `neoforge.mods.toml` 的 type 字段为准。
- 本地 ImmersivePortalsModForNeo 的 `aede93a`（6.0.7，Apache-2.0）提供了隔离视角列表的架构参考。其 Gradle 属性指向较早的 Sodium 0.5.11。本实现独立编写，按上述两个版本核对注入签名和队列寿命。Sodium 源码按 PolyForm Shield 1.0.0 查阅，发行包和源码均不随本交付再分发。
- 扩展版本前需复核包布局、`RenderSection` 的状态与任务类型、`ChunkRenderList` 构造和添加方法、批次生命周期、`BlockRenderer` 和事件顺序。在完成真实客户端对照前保留 UNKNOWN 诊断。
- 对照 EntityCulling 时还要检查其 `CullableMixin` 目标、方法描述符和合并顺序。Sodium Extra 独立安装的对照可见两类对象。本机 0.9.3 在加载时另有 `accesstransformer.cfg` 缺失诊断。未修改第三方 JAR。
