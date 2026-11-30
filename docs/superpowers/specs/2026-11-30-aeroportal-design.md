# Aero Portals —— 面向 Create Aeronautics 的跨维度传送门模组（设计规格）

- 日期：2026-11-30
- 状态：待用户审阅
- 目标平台：Minecraft 1.21.1 / NeoForge 21.1.x / Java 21
- 参考实现：Immersive Portals (Neo) 6.0.7（**只读参考，不复制代码、不引依赖**，Apache-2.0）

---

## 1. 背景与目标

Create Aeronautics（Simulated 1.3.3）把飞船变成有真实物理的刚体（Sable `SubLevel`）。现有传送门模组（Immersive Portals）假定门是静止的世界几何体，无法处理：

- 门装在会平移/旋转的刚体上；
- 玩家站在高速飞行的船上过门时，需要继承船的速度与角速度；
- 门两侧分属不同维度，且门本身在移动。

**目标**：一个独立模组，提供可挂载在动态结构上的跨维度传送门，过门时物理状态连续。

**成功标准**：

1. 静态门（世界坐标）在同维度与跨维度都能正确传送与透视；
2. 门可绑定 `SubLevel`，随其平移/旋转，客户端插值无抖动；
3. 玩家/实体/乘客过门后位置、速度、朝向连续，不出现"船在飞、人掉落"；
4. 双向语义成立：过门再原路返回，回到出发位置与速度（误差在容差内）；
5. 无 Sable 时模组仍可用（仅静态门），不硬依赖 Aeronautics。

---

## 2. 范围

### 做

- 传送门数据模型与持久化（世界门 / 船载门）
- 同维度与跨维度的透视渲染
- 实体跨越检测与传送（位置/速度/朝向/乘客）
- 船载绑定（姿态同步 + 客户端插值）
- 客户端外来维度缓存与区块订阅协议
- 最少的配置项（渲染距离、订阅半径、是否允许跨维度）

### 不做（v1 明确排除）

- 门框自动搜索与门生成器（不自动从黑曜石/任意形状生成门）
- 镜像（mirror）、缩放变化、重力方向变化
- 多层嵌套（门中门超过 1 层）——v1 只渲染 1 层，更深的嵌套退化为不透明纯色
- 传送门枪、命令系统、GuideME 文档站
- 与 Immersive Portals 的互操作或数据兼容

---

## 3. 术语与数据模型

### 3.1 坐标系

`FrameSpace` 有两种：

- `WORLD`：端点姿态固定在世界坐标。
- `SUBLEVEL(uuid)`：端点姿态由该 Sable 子层级（飞船）的位姿决定，每 tick 变化。

### 3.2 PortalEndpoint（门的一侧）

```
PortalEndpoint
  frameSpace : FrameSpace
  localOrigin : Vec3        // 端点自身坐标系内的原点（相对世界原点 或 相对 SubLevel 原点）
  axisW, axisH : Vec3       // 单位向量，门面两条边
  width, height : double
  normal        : Vec3      // axisW × axisH，指向"进入侧"
```

世界姿态求解：
- `WORLD`：`pose = identity`
- `SUBLEVEL`：服务端 `subLevel.logicalPose()`，客户端 `subLevel.renderPose(partialTicks)`

### 3.3 PortalLink（一对门）

```
PortalLink
  id : UUID
  a, b : PortalEndpoint          // 两侧
  dimA, dimB : ResourceKey<Level>
  bidirectional : true（v1 固定）
```

映射规则：把点从 A 侧局部坐标 `(u, v, d)` 映射到 B 侧局部坐标 `(width - u, v, -d)`，其中 `u,v ∈ [0,width]×[0,height]`，`d` 为沿法向的有符号距离。

**为什么是 `width - u` 而不是 `u`**：两侧基底都按右手系定义时，`(u,v,d) → (u,v,-d)` 的线性部分行列式为 `-1`，属于镜像反射而非刚体旋转——玩家过门后左右手互换、视角左右颠倒。绕 `axisH` 旋转 180°（`W→-W, H→H, N→-N`）行列式为 `+1`，同时满足「从 A 正面进入、从 B 正面走出」。实现必须用行列式断言（`det == +1`）锁死这一点。

**双向一致性要求**：对同一实体连续两次过门，位置与速度回到原值（浮点容差 1e-6 相对误差）。

### 3.4 数据存储

- 服务端：`SavedData`（`aeroportal_links`），随存档持久化。
- 客户端：由服务端同步的只读副本，用于渲染与预测。

---

## 4. 架构

### 4.1 模块划分

```
com.aeroportal
  portal/     PortalEndpoint, PortalLink, PortalLinkManager, PortalGeometry（局部坐标与平面数学）
  teleport/   PortalCrossingDetector, PortalTeleportService, FrameVelocity
  frame/      PortalFrameProvider（接口）, WorldFrameProvider, SubLevelFrameProvider（可选适配）
  client/     RemoteLevelCache, RemoteLevelRenderer, PortalViewComposer, PortalCamera
  net/        PortalStatePayload, PortalViewSubscribePayload, PortalChunkPayload, PortalEntityPayload
  compat/     sable/（仅在检测到 Sable 时加载的适配类）
  config/     AeroPortalConfig
```

### 4.2 依赖方向（硬约束）

```
client  → portal, net
teleport → portal, frame
frame   → portal
compat/sable → frame, portal      （单向，绝不反向）
portal  → 无内部依赖
```

`compat/sable` 只能被 `SubLevelFrameProvider` 通过反射式/类隔离方式加载，**核心包不得出现任何 `dev.ryanhcode.sable` 的 import**，否则无 Sable 环境会 `NoClassDefFoundError`。

### 4.3 不使用 Mixin

优先使用 NeoForge 公开事件与 API：

- 渲染插入点：`RenderLevelStageEvent`（AFTER_ENTITIES / AFTER_TRANSLUCENT）
- 实体 tick 与传送：`ServerTickEvent` + `Entity.changeDimension(...)`
- 网络：自定义 `CustomPacketPayload`
- 客户端维度构造：直接实例化 `ClientLevel` 与 `LevelRenderer`

**若实现过程中发现必须使用 Mixin，需在本文档追加一节说明理由与注入点**，不得静默引入。

---

## 5. 渲染管线（跨维度透视）

### 5.1 总体思路：斜近裁剪面（oblique near plane）

对每个可见门：

1. 计算**虚拟相机**：`camDest = M_dest ∘ M_src⁻¹ ∘ camPlayer`（`M` 为端点世界姿态）。
2. 用虚拟相机渲染**目标维度**（同维度时为当前维度，跨维度时为 `RemoteLevelCache` 里的 `ClientLevel`）。
3. 把门面本身当作**近裁剪面**，修改投影矩阵第三行，裁掉门框外的一切。
4. 用门面在屏幕空间的 AABB 做 scissor，避免画出屏幕外区域。

不引入 stencil（1.17+ 主 framebuffer 不保证 stencil 通道）、不使用 FBO（避免分辨率与透明混合问题）。

### 5.2 关键实现点

- 投影矩阵修改：Lengyel 斜裁剪面公式，在视图空间计算平面方程后替换投影矩阵第三行。
- 相机位置必须用 **double** 计算（Sable 位姿是双精度），仅在提交给渲染时转 float，避免远距离船的抖动。
- 递归：门内看到另一扇门时，最多递归 1 层；超过则跳过该门的透视（画为纯色）。
- 与光影（Iris/Oculus）兼容不在 v1 保证范围内，需在文档中标注。

### 5.3 渲染顺序

```
主场景（不透明）
  → 每个可见门：设置虚拟相机 + 裁剪面 + scissor
      → 目标维度不透明
      → 目标维度实体
      → 目标维度半透明
  → 主场景（半透明）
  → 门框/门面本身
```

---

## 6. 跨维度客户端

### 6.1 RemoteLevelCache

每个外来维度持有：

- 一个 `ClientLevel`（由维度类型 + 种子 + `ClientLevelData` 构造）
- 一个独立的 `LevelRenderer` 实例
- 一份区块存储（`RemoteChunkStorage`），供 `ClientLevel` 的 chunk source 读取
- 引用计数：无门引用时延迟 N 秒后释放，避免频繁重建

构造签名以 1.21.1 实际源码为准，实现前须用反编译源码或 `javap` 核对（`LevelRenderer`、`ClientLevel`、`ClientChunkCache`）。

### 6.2 区块订阅协议

```
C→S  PortalViewSubscribe(portalId, radiusChunks)
S→C  PortalChunk(dim, chunkX, chunkZ, byte[] vanillaChunkSerialized)
S→C  PortalViewUnsubscribe(portalId)
```

- 服务端按门的目标端点位置，向订阅者发送半径内区块；区块用原版 `ChunkSerializer` 序列化，保证与原版一致。
- 客户端写入 `RemoteChunkStorage`，触发对应 section 的重网格化。
- 退订或超出半径时发送卸载标记（不立即释放内存，交给引用计数）。

### 6.3 实体镜像（M4 子步）

先只渲染地形；实体作为独立子步：服务端对订阅区域内的实体下发轻量快照（id、类型、位置、朝向、速度），客户端在远端维度里构造**仅渲染用**的实体实例，不做 tick。

---

## 7. 传送与物理继承

### 7.1 跨越检测

对每个候选实体（每 tick）：

1. 计算上一 tick 与本 tick 相对门平面的有符号距离 `d0, d1`；
2. `d0 * d1 < 0` 且穿越点投影落在门矩形内；
3. 触发传送，并设置过门冷却（默认 10 tick），防止来回抖动。

### 7.2 变换公式

```
p' = M_dest ∘ mirror ∘ M_src⁻¹ (p)
v' = R_dest ∘ R_src⁻¹ ( v + ω_frame × (p - c_frame) ) + v_frame
q' = q_dest ∘ q_src⁻¹ ∘ q

其中 ω_frame × (p - c_frame) 先在本侧参考系内计算（切向速度），再整体旋转到目标侧，最后叠加刚体线速度 v_frame。
```

- `v_frame` / `ω_frame` / `c_frame`：门所在刚体的线速度、角速度、质心（`WORLD` 门全为 0）。
- 骑乘：先传送乘客再传送坐骑，或整体迁移，保持 `startRiding` 关系。
- 抛射物、掉落物走同一路径，但**不**叠加 `v_frame` 以外的特殊处理。

### 7.3 边界情况

| 情况 | 处理 |
|---|---|
| 实体正好落在门平面上（d≈0） | 视为未跨越，下一 tick 再判 |
| 过门后立刻反向 | 冷却期内不触发 |
| 实体尺寸大于门 | 仍传送，但记录日志（v1 不做体积裁剪） |
| 跨维度 | 使用 `changeDimension`，传送后触发目标维度区块预载 |
| 玩家在船上过门 | 玩家相对船的位置保持不变（用船的局部坐标做中介） |

---

## 8. 船载绑定

- 服务端每 tick 读取 `SubLevel.logicalPose()`，计算端点世界姿态；与上一 tick 比较，超过阈值（位置 1e-4 或角度 0.1°）才发 `PortalStatePayload`。
- 客户端保存最近两个状态，用 `renderPose(partialTicks)` 等价的插值（或直接使用 Sable 客户端的 `renderPose`）计算当前帧姿态。
- 姿态精度：全链路 double；只在提交渲染矩阵时降为 float。
- 若 SubLevel 被移除/合并，端点自动解绑并退化为世界门（保留最后姿态），避免悬空门。

---

## 9. 网络协议

| Payload | 方向 | 频率 | 说明 |
|---|---|---|---|
| `PortalLinkSyncPayload` | S→C | 变化时 | 门的完整定义（含两侧端点） |
| `PortalStatePayload` | S→C | ≤ 每 tick，变化时 | 端点世界姿态（double） |
| `PortalViewSubscribePayload` | C→S | 变化时 | 订阅某门的透视 |
| `PortalChunkPayload` | S→C | 按需 | 目标维度区块 |
| `PortalEntityPayload` | S→C | 每 N tick | 远端实体快照（M4） |

所有 payload 需通过 NeoForge `PayloadRegistrar` 注册，并做大小上限校验（区块包分片）。

---

## 10. 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `enableCrossDimension` | true | 关闭后跨维度门只做传送不做透视 |
| `viewRadiusChunks` | 8 | 透视订阅半径 |
| `maxVisiblePortals` | 4 | 每帧最多渲染几扇门的透视 |
| `nestedRenderDepth` | 1 | 门内门递归层数 |
| `teleportCooldownTicks` | 10 | 过门冷却 |

---

## 11. 测试与验收

### 11.1 服务端 GameTest（可自动化）

1. 静态门传送：位置/速度/朝向映射正确；
2. 双向一致性：过门再返回，位置与速度回到原值；
3. 移动参考系：给定 `v_frame` 与 `ω_frame`，验证 `v'` 的解析解；
4. 乘客与骑乘关系在传送后保持；
5. 冷却期内不重复触发；
6. 区块订阅记账：订阅/退订/越界时的服务端状态正确；
7. 无 Sable 环境下的降级路径（`WorldFrameProvider` 单独跑通）。

### 11.2 客户端（无法自动化）

远程构建机**无 xvfb**，透视渲染只能人工验证。人工清单：

- 同维度静态门：能看到对侧、边界无穿帮；
- 跨维度静态门：能看到另一维度地形；
- 船载门：门随船移动/旋转无抖动；
- 高速穿门：玩家落点与速度连续。

**验收纪律**：不得用"编译通过"或"GameTest 通过"声称渲染正确；渲染项必须标注"人工验证：未做/已做"。

### 11.3 构建环境

- Gradle：优先 9.0.0（远程机已缓存）；若不兼容 moddev 2.0.144 则改 9.2.1。
- NeoForge：优先 21.1.247（与 Aeronautics 对齐）；离线受限时回退 21.1.233（已缓存）并记录差异。
- 首次构建在远程机执行，产物回传校验。

---

## 12. 里程碑

| 阶段 | 内容 | 验收 |
|---|---|---|
| M1 | 数据模型 + 静态门传送（含速度/朝向继承） | GameTest 1-3, 5, 7 |
| M2 | 船载绑定（姿态同步 + 插值） | GameTest 4 + 人工 |
| M3 | 同维度透视（斜裁剪面） | 人工 |
| M4 | 跨维度（RemoteLevelCache + 区块订阅 + 实体镜像） | GameTest 6 + 人工 |
| M5 | 配置、性能、稳定性、文档 | 长跑 + 人工 |

每个里程碑独立可发布（M1 结束时已是可玩的"传送门"，只是没有透视）。

---

## 13. 风险与未决问题

| 风险 | 影响 | 缓解 |
|---|---|---|
| `ClientLevel` / `LevelRenderer` 构造签名在 1.21.1 有变化 | 阻塞 M4 | 实现前用反编译源码核对，先写最小可运行的第二维度渲染 demo |
| 区块序列化复用原版 API 的版本耦合 | 中 | 只依赖 `ChunkSerializer` 公开方法，签名变动时改一处 |
| 与光影（Iris/Oculus）冲突 | 中 | v1 不承诺；文档标注 |
| Sable API 在 2.0.4-37 与 2.0.6 之间有差异 | 中 | 只依赖 `logicalPose/renderPose/velocity` 三个入口，做适配层 |
| 无 xvfb 导致渲染无法自动回归 | 高 | 渲染逻辑尽量抽成纯函数（矩阵/裁剪）并用单元测试覆盖数学部分 |

**未决**：
1. 模组名与 mod id（暂定 `aeroportal`）待确认；
2. Veil 4.3.2 的 maven 仓库地址未定位（Aeronautics 依赖它，开发环境需要）；
3. 是否要求与官方 Immersive Portals 共存（当前设计不冲突，但两个模组的门会互相看不见）。
