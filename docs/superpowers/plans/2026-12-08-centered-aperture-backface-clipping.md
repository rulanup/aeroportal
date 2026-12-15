# Centered Aperture Back-Face Clipping Implementation Plan

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development 逐任务实现此计划。步骤使用复选框（`- [x]`）语法来跟踪进度。

**目标：** 裁掉同维度门两端中心面门洞格静态模型的 `d < 0` 半侧，并从门背面隐藏对应 Create/Flywheel 动态实例。

**架构：** 客户端纯几何工具从有向门端点导出中心面格子和平面，并执行带插值来源的多边形半空间裁剪。客户端把 link 几何发布为不可变快照；区块网格编译入口仅对命中格裁剪顶点，link/平面变化时标脏旧、新目标格。Create 动态剔除留在可选 Create client mixin，通过主源集的无 Create 类型门面查询同一快照。

**技术栈：** Java 21、NeoForge 21.1、Mixin、JOML、JUnit 5、Create 6.0.10/Flywheel 1.0.6（可选编译依赖）。

**规格：** `docs/superpowers/specs/2026-12-08-centered-aperture-backface-clipping-design.md`

## 全局约束

- 仅处理同维度 link 两端各自解析后满足 `PortalApertureCells.isCenteredOnBlockLayer(geometry)` 的门洞格；两端格子位置无需相同。
- 裁剪平面系数为 `n·x + w = 0`，其中 `n = geometry.normal()`、`w = -n·geometry.origin()`；保留 `d >= 0`，裁掉 `d < 0`。
- 多个不兼容平面命中同一格时 fail-open；精确位于 `d = 0` 的静态顶点保留，动态实例在 `d = 0` 可见。
- link/解析几何变化时，旧、新快照中所有受影响的门洞格所在区块都要重建；拆门时旧格子也必须标脏。
- 客户端网格编译工作线程只读不可变快照；客户端世界生命周期清理快照。
- Create/Flywheel 类型只能出现在可选 `src/createCompat` 源集；渲染 Mixin 只能列在可选 Mixin 配置的 `client` 列表。主源集不引入 Create 硬依赖。
- 不修改服务端 `CavityMirror` 或 `PortalKineticIndex` 行为。
- 所有 Gradle 验证由主会话串行运行：先无 Create 执行 `gradlew clean test build`；含 Create 验证随后执行。临时 `run/mods` Create jar 必须清理，`libs/create-1.21.1-6.0.10.jar` 必须恢复。
- 最终部署到 `D:\pcl2\.minecraft\versions\1.21.1-NeoForge_21.1.230\mods\aeroportal-0.1.0.jar`，构建包和部署包 SHA256 必须一致。

## 审查重点（Review Focus）

- 反向门端点、反向法向：每个端点使用自己的解析几何，且只有各自 `d < 0` 被裁掉。
- 对应门洞格落在不同 BlockPos：两端仍都进入快照；不能错误地只处理相交格。
- 精确共面顶点与三角/四边形交点：`d = 0` 保留，边属性插值连续且不丢面。
- 重叠中心面门有不兼容法向：该格 fail-open，不能任意选一个门平面切模型或隐藏实例。
- 门新增、移动、移除及 level teardown：线程安全发布快照并重建旧/新区块，避免 stale mesh 或跨世界状态泄漏。

---

### 任务 1：中心面裁剪几何和端点快照构建

**文件：**
- 创建：`src/main/java/com/aeroportal/client/PortalApertureClipMath.java`
- 测试：`src/test/java/com/aeroportal/client/PortalApertureClipMathTest.java`

- [x] **步骤 1：先写几何与格子行为测试**

测试方法：
- `buildIncludesCenteredApertureCellsForBothEndpointsIndependently`：同维度 2×2 link 的 A/B 两端中心面各贡献 4 个格子；A/B 位于不同坐标仍都包含。
- `buildIgnoresNonCenteredAndCrossDimensionEndpoints`：边界面与异维度 link 不进入中心面裁剪快照。
- `planeCoefficientsMatchPortalSignedDistance`：平面系数对原点为 0，对 `origin + normal` 为 1，对 `origin - normal` 为 -1；翻转几何后符号翻转。
- `clipPolygonKeepsPositiveHalfAndInterpolatesCrossings`：跨平面的凸四边形裁成 `d >= 0` 多边形，边界交点来自正确边且插值参数正确。
- `clipPolygonKeepsCoplanarVerticesAndDropsNegativeOnlyPolygon`：共面顶点保留，全负多边形为空。
- `conflictingPlanesForOneCellFailOpen`：同格不兼容平面被标记为歧义，不输出任选平面。

- [x] **步骤 2：运行目标测试确认因缺少 API 而失败**

运行：`gradlew test --tests 'com.aeroportal.client.PortalApertureClipMathTest' --console=plain`
预期：测试编译失败，缺少 `PortalApertureClipMath`。

- [x] **步骤 3：实现 `PortalApertureClipMath`**

定义不可变 `Plane(nx, ny, nz, w)`、`ClipVertex(position, edgeStart, edgeEnd, interpolation)` 和 `BuildResult(planes, ambiguousPositions)`；提供 `Plane.from(PortalGeometry)`、`Plane.signedDistance(Vector3d)`、`build(Collection<PortalLink>, ResourceKey<Level>, PortalFrameProvider)`、`clipPolygon(Plane, List<Vector3d>)` 与 `shouldRenderDynamic(BuildResult, BlockPos, Vector3d)`。`BuildResult.planeAt(BlockPos)` 对未命中或歧义格返回 null。每个同维度 endpoint 独立解析，仅枚举中心面；同向共面重复合并，不兼容平面标歧义并 fail-open。

- [x] **步骤 4：运行目标测试确认通过**

运行：`gradlew test --tests 'com.aeroportal.client.PortalApertureClipMathTest' --console=plain`
预期：全部上述测试通过。

### 任务 2：客户端快照生命周期与静态区块网格裁剪

**文件：**
- 创建：`src/main/java/com/aeroportal/client/ClientPortalApertureClip.java`
- 创建：`src/main/java/com/aeroportal/client/PortalApertureClipContext.java`
- 创建：`src/main/java/com/aeroportal/client/PortalApertureVertexConsumer.java`
- 创建：`src/main/java/com/aeroportal/mixin/client/BlockRenderDispatcherMixin.java`
- 创建：`src/main/java/com/aeroportal/mixin/client/SectionCompilerPortalClipMixin.java`
- 创建：`src/main/java/com/aeroportal/mixin/client/RenderChunkRegionAccessor.java`
- 修改：`src/main/resources/aeroportal.mixins.json`
- 测试：`src/test/java/com/aeroportal/client/ClientPortalApertureClipTest.java`
- 测试：`src/test/java/com/aeroportal/client/PortalApertureVertexConsumerTest.java`

- [x] **步骤 1：先写快照/背侧决策测试**

测试方法：
- `matchingFrontSideIsVisibleAndBackSideIsHidden`：命中格的 `d > 0` 与 `d = 0` 可见，`d < 0` 隐藏。
- `nonApertureAndAmbiguousCellsRemainVisible`：未命中或歧义格始终保留原渲染。
- `snapshotDiffIncludesRemovedAndAddedCells`：重建差集包含旧、新快照的全部位置。

- [x] **步骤 2：运行目标测试确认缺少实现时失败**

运行：`gradlew test --tests 'com.aeroportal.client.ClientPortalApertureClipTest' --console=plain`
预期：目标 API 不存在导致测试编译失败。

- [x] **步骤 3：实现客户端快照、重建和编译期顶点裁剪**

`ClientPortalApertureClip` 在客户端 tick/link 刷新及 level teardown 时解析并发布不可变快照；按旧/新快照差异将对应 `BlockPos` 所在 section 标脏。`SectionCompilerPortalClipMixin` 建立编译线程的维度和 section 原点上下文；`BlockRenderDispatcherMixin` 只在该上下文内、对命中中心面格的 baked-model 发射路径包裹 `VertexConsumer`。消费方把区段相对顶点还原为世界坐标查询平面，按任务 1 的交点来源插值顶点属性，并以退化四边形承载裁后三角形。非命中格完全透传。不得在编译工作线程解析 Sable frame 或读可变 link 集合。

- [x] **步骤 4：运行目标测试并检查两侧重建**

运行：`gradlew test --tests 'com.aeroportal.client.ClientPortalApertureClipTest' --console=plain`
预期：所有快照、背侧判定和添加/删除 diff 测试通过；旧、新格均被纳入重建集合。

### 任务 3：Create KBER 与 Flywheel 动态实例背侧剔除

**文件：**
- 创建：`src/createCompat/java/com/aeroportal/compat/create/bridge/mixin/KineticBlockEntityRendererMixin.java`
- 创建：`src/createCompat/java/com/aeroportal/compat/create/bridge/mixin/FlywheelVisualMixin.java`
- 修改：`src/createCompat/resources/aeroportal.create.mixins.json`
- 使用接口：`ClientPortalApertureClip.shouldRenderDynamic(Level, BlockPos, Vec3)`；无匹配/歧义格返回 true，仅匹配平面且相机 `d < 0` 返回 false。其裁剪结果委托任务 1 的 `PortalApertureClipMath.shouldRenderDynamic`。

- [x] **步骤 1：按接口契约实现可选 client mixin**

KBER fallback 与 Flywheel instance 各自检查动态门洞方块位置和当前 render camera；在门背侧跳过对应动态实例，其他 BE/instance 不受影响。Flywheel/Create 类型只存在于 `src/createCompat`；Mixin 仅放在 `aeroportal.create.mixins.json` 的 `client` 列表，且应以字符串 target 安全处理 Flywheel 可选类。

- [x] **步骤 2：验证源码配置结构及有 Create 编译**

由主会话在任务 4 的 Create-enabled Gradle 验证阶段编译；检查展开配置只在 Create 存在时打包，client mixin 不进入 common/server mixin 列表。不得由本任务并行启动 Gradle。

### 任务 4：串行验证、可选 Create 检查与部署

**文件：**
- 无新增生产文件；验证任务 1–3 的集成结果并部署最终 jar。

- [x] **步骤 1：验证 Create 编译 jar 和临时运行 jar 状态**

确认 `libs/create-1.21.1-6.0.10.jar` 存在；若 `run/mods/create-1.21.1-6.0.10.jar` 已存在，先记录并保留它，绝不覆盖。

- [x] **步骤 2：串行执行无 Create 干净验证**

在配置阶段确保 Create jar 不参与（临时移动到唯一备份路径并在 `finally` 恢复），执行：`gradlew clean test build --console=plain`。
预期：退出码 0、全部测试通过、无 Create 类/配置被打入无 Create jar。

- [x] **步骤 3：按需串行执行 Create-enabled 验证**

在 `libs` 编译 jar 可见的前提下，单独执行 `gradlew clean test build --console=plain`，检查可选 client mixin 类、配置与主 jar 内容。若临时复制进 `run/mods` 执行 GameTest，使用 `try/finally` 移除本次创建的副本；恢复 libs 原件并确认临时文件状态。

- [x] **步骤 4：部署并比较 SHA256**

仅在最终构建通过后覆盖 PCL2 目标 jar。分别对构建包和部署包运行 `Get-FileHash -Algorithm SHA256`，要求哈希完全一致。
