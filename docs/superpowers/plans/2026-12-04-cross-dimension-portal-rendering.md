# Cross-Dimension Portal Rendering Implementation Plan

> **面向 AI 代理的工作者：** 必需子技能：使用 executing-plans 逐任务实现此计划。步骤使用 `- [ ]` 跟踪。

**目标：** 透过跨维度门渲染目标维度隔离的区块、光照、天空和雾效。

**架构：** 服务端按目标维度推送完整区块快照和渲染环境状态；客户端以 `ResourceKey<Level>` 隔离数据，以不读取当前世界区块的远端视图烘焙网格。跨维度视图使用现有门相机、FBO 和合成流程，但跳过源维度 `LevelRenderer`，改绘远端地形与目标环境。

**技术栈：** Java 21、Minecraft 1.21.1、NeoForge 21.1.249、现有 NeoForge payload、JUnit 5、GameTest、`RenderLevelStageEvent` 与现有 portal FBO。

**规格：** `docs/superpowers/specs/2026-12-04-cross-dimension-portal-rendering.md`

## 全局约束

- 使用分支 `fix/prediction-crossing-20261203`；不创建额外分支。
- 保留五项 untracked：`.vscode/`、`ip_ref.txt`、`ssh_config.json`、`SectionRenderDispatcherTimingMixin.java`、`ServerChunkCacheTimingMixin.java`。
- 不把远端区块写入当前维度的 `ClientChunkCache`、区块实体表或光照引擎。
- 目标维度坐标不得参与跨维度激活／视距判定；同维度的既有距离判定保持现状。
- 不增加依赖；网络包维度 ID 在接收边界解析为 `ResourceKey<Level>`。
- 只显式暂存本次修改的源码文件。
- 远程门禁依次运行：`./gradlew test`、冷世界 `./gradlew runGameTestServer`、`./gradlew runGameTestServer -PsableMod`、`./gradlew build`。

## 文件清单

- 修改 `src/main/java/com/aeroportal/teleport/PortalViewStreamer.java`：跨维度激活、完整区块队列和目标环境状态推送。
- 创建 `src/main/java/com/aeroportal/net/PortalDimensionStatePayload.java`：目标维度渲染元数据的服务端到客户端 payload。
- 创建 `src/main/java/com/aeroportal/client/RemoteDimensionState.java`：不可变目标维度渲染状态。
- 创建 `src/main/java/com/aeroportal/client/RemoteDimensionStateCache.java`：按 ResourceKey 保存目标维度状态。
- 修改 `src/main/java/com/aeroportal/AeroPortalsNetwork.java`：环境状态 payload 注册及区块／卸载 payload 的维度 ID 边界解析。
- 修改 `src/main/java/com/aeroportal/client/RemoteChunkStorage.java`、`RemoteChunkData.java`、`RemoteBlockView.java`、`RemoteMeshCache.java`、`RemoteChunkMesh.java`：ResourceKey 隔离、目标高度解码和远端只读视图。
- 修改 `src/main/java/com/aeroportal/client/ClientPortalSubscription.java`：登出／换世界时清理目标维度状态。
- 修改 `src/main/java/com/aeroportal/client/RemoteTerrainRenderer.java`：按目标环境渲染远端区块，不从当前维度回退读取。
- 创建 `src/main/java/com/aeroportal/client/RemoteDimensionEnvironmentRenderer.java`：绘制目标维度天空／雾效背景与环境色。
- 修改 `src/main/java/com/aeroportal/client/PortalRenderHook.java`：跨维度门使用隔离远端 FBO 路径。
- 修改 `src/main/java/com/aeroportal/client/ClientSmokeHarness.java`：cross-dimension smoke 开启时断言目标数据到达且网格实际绘制。
- 修改 `src/test/java/com/aeroportal/teleport/PortalViewStreamerTest.java`、`src/main/java/com/aeroportal/gametest/PortalTeleportGameTest.java`、`src/test/java/com/aeroportal/net/PayloadCodecTest.java`。
- 创建 `src/test/java/com/aeroportal/client/RemoteDimensionStateTest.java`、`RemoteChunkStorageTest.java`、`RemoteChunkDataDimensionTest.java`、`RemoteBlockViewTest.java`、`RemoteDimensionEnvironmentRendererTest.java`。

## 审查重点（Review Focus）

1. **源／目标坐标重合：** 两个维度同一 chunk 坐标存有不同方块时，远端视图只显示目标维度快照；由 `RemoteChunkStorageTest` 和客户端 cross-dimension smoke 覆盖。
2. **维度坐标距离很近：** 玩家已进入跨维度门激活范围时，即使两侧坐标相同或相邻，也必须推送目标区块；由 streamer 单测和 GameTest 覆盖。
3. **不同高度与负 Y：** 目标高度范围以外的区段不可读，范围内负 Y／高 Y 区段可正确解码；由 `RemoteChunkDataDimensionTest` 覆盖。
4. **无目标天空光或环境状态变化：** 下界等无天空光环境不能套用源维度天空亮度；目标 time/weather 状态更新后远端环境使用新状态；由状态／环境渲染测试覆盖。
5. **并发门与卸载：** 重叠远端区域仍被其它门引用时不可释放；维度切换、断开或 world replacement 后不得留下旧数据；由存储单测和既有 streaming overlap GameTest 覆盖。

---

### 任务 1：跨维度完整区块与环境状态流

**文件：**
- 修改：`src/main/java/com/aeroportal/teleport/PortalViewStreamer.java`
- 创建：`src/main/java/com/aeroportal/net/PortalDimensionStatePayload.java`
- 修改：`src/main/java/com/aeroportal/AeroPortalsNetwork.java`
- 测试：`src/test/java/com/aeroportal/teleport/PortalViewStreamerTest.java`
- 测试：`src/test/java/com/aeroportal/net/PayloadCodecTest.java`
- 测试：`src/main/java/com/aeroportal/gametest/PortalTeleportGameTest.java`

- [ ] **步骤 1：写失败的跨维度需求测试**

在 `PortalViewStreamerTest` 中增加 `crossDimensionCoordinatesDoNotSuppressStreaming`：固定玩家在 `(8, 8)`、目标区块中心 `(0, 0)` 且两侧维度不同，期望跨维度仍需流式；另测 `sameDimensionNearExitStillUsesVanillaChunks`。新增签名 `needsRemoteStreaming(double playerX, double playerZ, int clientViewDistance, int exitChunkX, int exitChunkZ, boolean crossDimension)`，让跨维度分支优先于坐标距离。

- [ ] **步骤 2：运行测试确认失败**

运行：`./gradlew test --tests '*PortalViewStreamerTest*'`

预期：新跨维度断言因现有距离判定返回 false 而失败。

- [ ] **步骤 3：实现跨维度排队与 payload**

`collectSide` 先按入口门激活范围选玩家；跨维度目标不比较两侧坐标距离，并设置为发送完整区块。把 `Target` / `Pending` 的内部维度字段改为 `ResourceKey<Level>`，只在 payload 边界编码 ID。新增 `PortalDimensionStatePayload`，字段为 dimension ID、min build height、height、dimension type ID、dimension effects ID、hasSkyLight、hasCeiling、ultraWarm、ambientLight、gameTime、dayTime、rainLevel、thunderLevel。跨维度目标激活时发送状态，并在目标保持激活期间每 20 tick 刷新一次；目标区块仍按原有半径和逐 tick 预算由近及远推送。跨维度队列完成时不发送旧 `PortalTerrainPayload` 高度线框；`AeroPortalsNetwork.handleSubscribe` 对跨维度链接同样不发送高度线框 payload，完整区块由靠近门时的 `PortalViewStreamer` 发送。

- [ ] **步骤 4：测试 payload 往返与跨维度 GameTest**

在 `PayloadCodecTest` 增加 `portalDimensionStatePayloadRoundTripsAllEnvironmentFields`，逐字段断言 payload round-trip。在 `PortalTeleportGameTest` 增加 `testCrossDimensionPortalStreamsTargetChunksAndDimensionState`：玩家靠近 overworld 入口后，断言收到 dimension state，且目标 nether 出口区块 NBT 到达；目标坐标与入口坐标重合也必须收到；跨维度目标不得以 `PortalTerrainPayload` 代替区块数据。保留既有同维度 streaming/unload/overlap 测试。

- [ ] **步骤 5：运行任务测试**

运行：`./gradlew test --tests '*PortalViewStreamerTest*' --tests '*PayloadCodecTest*'`，随后 `./gradlew runGameTestServer`

预期：JUnit 定向测试通过；GameTest 汇总包含新增跨维度用例并全绿。

### 任务 2：目标维度状态、可变高度解码与缓存隔离

**文件：**
- 创建：`src/main/java/com/aeroportal/client/RemoteDimensionState.java`
- 创建：`src/main/java/com/aeroportal/client/RemoteDimensionStateCache.java`
- 修改：`src/main/java/com/aeroportal/AeroPortalsNetwork.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteChunkStorage.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteChunkData.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteBlockView.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteMeshCache.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteChunkMesh.java`
- 修改：`src/main/java/com/aeroportal/client/ClientPortalSubscription.java`
- 创建：`src/test/java/com/aeroportal/client/RemoteDimensionStateTest.java`
- 创建：`src/test/java/com/aeroportal/client/RemoteChunkStorageTest.java`
- 创建：`src/test/java/com/aeroportal/client/RemoteChunkDataDimensionTest.java`
- 创建：`src/test/java/com/aeroportal/client/RemoteBlockViewTest.java`

- [ ] **步骤 1：写失败的维度状态与键隔离测试**

`RemoteDimensionState` 是 `record RemoteDimensionState(ResourceKey<Level> dimension, int minBuildHeight, int height, ResourceLocation dimensionTypeId, ResourceLocation effectsId, boolean hasSkyLight, boolean hasCeiling, boolean ultraWarm, float ambientLight, long gameTime, long dayTime, float rainLevel, float thunderLevel)`；`RemoteDimensionStateCache` 提供 `put(RemoteDimensionState)`, `get(ResourceKey<Level>)`, `clear(ResourceKey<Level>)`, `clear()`。新增 `sameChunkCoordinatesRemainIsolatedByDimension`：两个维度在相同 chunk 坐标分别存放方块 A/B，清理一个维度后另一个维度仍只含自己的方块。新增 `dimensionStateUpdatesAreIsolated`：更新其中一个维度状态不影响另一个；新增 `clearRemovesAllDimensionStates` 验证断线清理。

- [ ] **步骤 2：运行测试确认失败**

运行：`./gradlew test --tests '*RemoteChunkStorageTest*' --tests '*RemoteDimensionStateTest*'`

预期：测试因缺少 ResourceKey 缓存 API／目标状态缓存而无法编译或失败。

- [ ] **步骤 3：实现 ResourceKey 缓存与网络边界解析**

将区块和网格缓存 API 的维度参数统一为 `ResourceKey<Level>`；`AeroPortalsNetwork` 将 chunk/unload payload 字符串解析一次后传入缓存。维持既有 `RemoteChunkData.decode(chunkX, chunkZ, tag)` 默认高度入口以兼容原调用，新增 `decode(int chunkX, int chunkZ, CompoundTag tag, int minBuildHeight, int height)` 解码入口；section index 使用目标高度范围计算，不再固定为 24 个 section。`RemoteChunkData` 增加实例方法 `sectionCount()`、`sectionBaseY(int sectionIndex)`，`RemoteChunkMesh.bakeChunk` 按目标数据 section count 遍历。`AeroPortalsNetwork` 将环境状态 payload 写入 `RemoteDimensionStateCache`；`ClientPortalSubscription.onLoggingOut` 清空远端区块、网格和环境缓存。

- [ ] **步骤 4：写并运行高度、光照与群系回归测试**

在 `RemoteChunkDataDimensionTest` 增加 `decodeUsesDimensionBuildHeight`：构造高度范围为 `0..256` 的目标区块 NBT，断言 Y=0 与 Y=240 的区段可解码、Y=-16 与 Y=256 不可访问，并断言 SkyLight/BlockLight 与 biome palette 保持原值。在 `RemoteBlockViewTest` 增加 `missingSkyLightUsesTargetDimensionCapability`，验证 Nether 状态不回退为 SkyLight 15。

- [ ] **步骤 5：实现无源世界回退的远端视图**

为 `RemoteBlockView` 增加远端构造路径，显式接收目标 registry access 与目标高度；远端路径不持有当前 `Level`，因此 `getBlockState`、`getBrightness`、`getBlockTint` 只能读目标快照／共享注册表。缺失远端 SkyLight 时按目标状态决定默认值，不将无天空光维度设成天空亮度 15。更新 `RemoteMeshCache` 的读写调用及失效路径以使用同一 ResourceKey。`ClientPortalSubscription.onLoggingOut` 清理所有远端区块、网格和维度状态。

- [ ] **步骤 6：运行客户端数据测试**

运行：`./gradlew test --tests '*RemoteDimensionStateTest*' --tests '*RemoteChunkStorageTest*' --tests '*RemoteChunkDataDimensionTest*' --tests '*RemoteBlockViewTest*' --tests '*RemoteChunkBitsTest*' --tests '*RemoteBlockTintTest*'`

预期：定向测试通过，既有区块 palette、bit packing 与 biome tint 测试仍全绿。

### 任务 3：目标维度天空／雾效与远端 FBO 渲染

**文件：**
- 创建：`src/main/java/com/aeroportal/client/RemoteDimensionEnvironmentRenderer.java`
- 修改：`src/main/java/com/aeroportal/client/RemoteTerrainRenderer.java`
- 修改：`src/main/java/com/aeroportal/client/PortalRenderHook.java`
- 修改：`src/main/java/com/aeroportal/client/ClientSmokeHarness.java`
- 创建：`src/test/java/com/aeroportal/client/RemoteDimensionEnvironmentRendererTest.java`

- [ ] **步骤 1：写失败的环境选择测试**

新增 `targetEnvironmentColorsUseTargetDimensionState`：以不同 effects ID、hasSkyLight、ambientLight、dayTime、rainLevel 和 thunderLevel 构造两个 `RemoteDimensionState`，断言天空／雾效颜色计算只使用传入目标状态，并对无天空光状态不产生 Overworld 天空色／亮度。颜色计算由纯函数 `colorsFor(RemoteDimensionState state, int biomeSkyColor, int biomeFogColor)` 承担，返回 `Colors(skyRgb, fogRgb)`。

- [ ] **步骤 2：运行测试确认失败**

运行：`./gradlew test --tests '*RemoteDimensionEnvironmentRendererTest*'`

预期：测试因远端环境渲染器尚不存在而失败。

- [ ] **步骤 3：实现目标环境背景渲染**

创建 `RemoteDimensionEnvironmentRenderer`，基于目标 dimension effects ID、目标 biome 的 sky/fog 颜色、DimensionType 光照属性及目标 time/weather 状态生成 FBO 背景与雾色。提供纯函数 `colorsFor(RemoteDimensionState state, int biomeSkyColor, int biomeFogColor)` 返回 `Colors(skyRgb, fogRgb)`，使环境选择可脱离 GL 测试。实现可在无目标 `ClientLevel` 的情况下运行；不能读取当前客户端维度的天空、天气或生物群系状态。

- [ ] **步骤 4：实现目标维度区块渲染入口**

在 `RemoteTerrainRenderer` 增加接收 `ResourceKey<Level>` 与 `RemoteDimensionState` 的远端渲染入口。远端入口使用目标高度、远端快照和 `RemoteBlockView`；不调用 `minecraft.level.hasChunkAt`、不读当前维度区块，并使用目标环境提供的光照参数烘焙／回放网格。

- [ ] **步骤 5：接入隔离 portal FBO 分支**

扩展 `PortalRenderHook.renderPortalView` 支持远端维度键。跨维度候选复用现有 camera transform、projection、FBO 和 `PortalSurfaceRenderer` 合成，但跳过 source `LevelRenderer.renderLevel`、source section collection 与本地玩家补画；先绘目标天空／雾效，再绘目标远端网格。保护现有同维度分支及 GL/FBO 状态恢复。新路径按目标 `ResourceKey<Level>` 选择状态和网格，并继续用现有门洞裁剪边界。

- [ ] **步骤 6：更新 cross-dimension Xvfb smoke 断言**

当已有 `-PcrossDim` 演示启用时，`ClientSmokeHarness` 找到目标维度不同于当前维度的链接，等待后断言目标维度缓存有区块、`RemoteTerrainRenderer` 实际绘制至少一个区块，并将 dimension ID 与绘制计数写入 success marker。无 `-PcrossDim` 时保留既有同维度冒烟路径。

- [ ] **步骤 7：运行环境与渲染验证**

运行：`./gradlew test --tests '*RemoteDimensionEnvironmentRendererTest*'`、`./gradlew build`。随后手动触发 `Client (Xvfb)` 并将 `crossDim=true`，检查 success marker、客户端日志和截图，确认目标区块只出现在门洞内且无源维度内容泄漏。

预期：定向测试与 build 通过；cross-dimension smoke marker 显示目标维度区块已收到且 remote draw count 大于 0。

## 最终交付验证

- [ ] 在指定分支按任务完成实现，并仅显式暂存本次源码文件。
- [ ] 依次运行并记录远程四门禁：`./gradlew test`、冷世界 `./gradlew runGameTestServer`、`./gradlew runGameTestServer -PsableMod`、`./gradlew build`。
- [ ] 逐文件核对本地与 `/home/guili/MCDev/aeroportal` 的源码树；保留远程原有 world/mods；根目录和系统 `/tmp` 不留任务残余。
- [ ] 提交并推送后确认 Build 与 `crossDim=true` 的 Client (Xvfb) 均在精确提交上全绿。
- [ ] 确认本机无 Java 进程后部署；核对远程构建、下载文件与安装 JAR 的大小和 SHA256。
