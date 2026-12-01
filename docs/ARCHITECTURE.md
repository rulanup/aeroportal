# 架构说明

本文说明 Aero Portals 的三层结构、关键类职责，以及几个**看起来奇怪但其实有原因**的设计决策。
"为什么"部分只写有证据的：要么有单测钉死，要么踩过坑之后才变成现在这样（对应 [PITFALLS.md](PITFALLS.md)）。

## 1. 三层与依赖方向

```
┌─────────────────────────────────────────────┐
│ client   渲染 / 缓存 / 冒烟 harness          │  可以读 portal、net
├─────────────────────────────────────────────┤
│ net      payload 定义与注册                  │  只承载数据
├─────────────────────────────────────────────┤
│ server   teleport / data / frame            │  可以读 portal
├─────────────────────────────────────────────┤
│ portal   纯数学（JOML）                      │  不 import 上层任何东西
└─────────────────────────────────────────────┘
```

硬约束：`com.aeroportal.portal` 不出现 `net.minecraft.client.*`。这样变换数学能在
`./gradlew test` 里跑，不需要启动客户端、不需要显示环境。唯一的例外是
`PortalEndpoint` / `PortalLink` 的序列化用到 `CompoundTag` —— 那是数据格式，不是渲染依赖。

## 2. 纯数学层

这一层决定"过门之后东西在哪、朝哪、多快"，全部是 JOML 上的纯函数。

| 类 | 职责 |
|---|---|
| `PortalGeometry` | 门一侧的矩形。record `(origin, axisW, axisH, width, height)`，局部坐标 `(u, v, d)`：`u` 沿 `axisW`、`v` 沿 `axisH`、`d` 是沿法向的有符号距离。构造时校验归一化/正交/正尺寸并做防御性拷贝 |
| `PortalTransform` | 两侧之间的刚体变换：`mapPosition`、`rotationBetween`、`rotateDirection`、`mapVelocity`、`mapRotation` |
| `FrameVelocity` | 刚体速度场 `linear + angular × (p - center)`，`at(p)` 求某点世界速度 |
| `Pose` | 不可变的 position + rotation |
| `FrameSpace` | sealed：`World` 或 `SubLevel(uuid)`（飞船坐标系） |
| `PortalEndpoint` | 门的一侧 = 坐标系 + 局部原点 + 两条轴 + 尺寸；`resolve(provider)` 折成世界几何 |
| `PortalLink` | 一对门（id + 两侧 + 两个维度），v1 固定双向 |
| `PortalCrossingDetector` | 用上一位姿与本位姿的线段与门面求交，判定跨越 |
| `TeleportCooldown` | 纯逻辑冷却表，挡掉过门乒乓 |
| `PortalCameraMath` | 由真实相机经门镜像出虚拟相机；相机在背面/平面上时返回 `null` |
| `RemoteTerrainMath` | B 维度坐标 → A 维度坐标，即 `PortalTransform` 的反向调用 |
| `ObliqueProjection` | Lengyel 斜近裁剪面，原地改投影矩阵第三行 |
| `PortalScreenBounds` | 把门四角投影到屏幕，得出 scissor 矩形 |

### 2.1 变换约定：为什么是 `width - u` 而不是 `u`

局部坐标映射写作 `(u, v, d) → (width - u, v, -d)`，几何上等于绕 `axisH` 转 180°
（`W → -W'`、`H → H'`、`N → -N'`）。

如果偷懒写成 `(u, v, -d)`，线性部分行列式是 **-1**，那是镜像反射而不是刚体旋转：玩家过门后
左右手互换、视角左右颠倒，而位置数值上看不出任何异常。`PortalTransformTest` 用行列式断言
把这件事锁死，改坏了会立刻红。

方向也要对上：法向取 `axisW × axisH`，规定它指向"进入侧"。这样 `signedDistance` 为正就是
站在门前、为负就是背后，跨越检测、虚拟相机取舍、斜裁剪面保留哪一侧全都复用这一个符号约定。

### 2.2 速度映射

```
v' = R_dst→src⁻¹ ( v - v_src_frame(p) ) + v_dst_frame(p')
```

顺序是先扣掉出发侧参考系速度（得到相对速度）、旋转到目标侧、再叠加目标侧参考系速度。
静止门（两侧 `FrameVelocity.ZERO`）时退化成纯旋转，模长不变 —— 这也是为什么船载门
即使物理还没接，公式层面已经就位。

### 2.3 首帧只采样，不判定

`PortalTeleportService` 第一次在 AABB 里看到某个实体时只记录位置，不做过门判定。
否则新生成实体会被 `(0,0,0) → 当前位置` 这条假线段判定为"穿门"，直接被拉去传送。
传送完成后立刻用新位置刷新采样，避免下一 tick 的线段横跨两扇门。

## 3. 服务端层

| 类 | 职责 |
|---|---|
| `AeroPortals` | `@Mod` 入口。注册 COMMON 配置；`ServerStartedEvent` 里建 `PortalLinkManager` 与 `PortalTeleportService`；登录时同步门列表（冒烟环境顺带建门） |
| `PortalLinkManager` | 门对索引（`create` / `get` / `all` / `remove`），存储委托给存档 |
| `PortalSavedData` | `SavedData`，挂在主世界 `dataStorage` 上，随存档持久化 |
| `PortalTeleportService` | `ServerTickEvent.Post`：每扇门逐侧扫 AABB 内的实体，判定跨越、查冷却、执行变换 |
| `WorldFrameProvider` | `PortalFrameProvider` 的唯一实现：世界坐标系恒等姿态，子层级返回 empty |
| `AeroPortalsNetwork` | `RegisterPayloadHandlersEvent`（**MOD 总线**）注册 4 个 payload；处理订阅请求 |

传送分两条路径：

- **同维度**：`entity.teleportTo(x, y, z)` + 直接设 `deltaMovement` / `yaw` / `pitch`
  （LivingEntity 还要同步 `yHeadRot` / `yBodyRot`，否则第三人称视角会歪），然后刷新采样。
- **跨维度**：先在目标位置加 `TicketType.PORTAL` 区块票（否则 `changeDimension` 落地时区块
  可能没加载、实体直接掉进虚空），再走 `changeDimension(DimensionTransition)`，最后丢掉采样
  （换维度后上一位姿没有意义）。

搜索范围是门四角的 AABB 外扩 2 格；门本身零厚度，所以 `boundingBox` 先补 0.5 格厚度避免退化。

## 4. 客户端层

| 类 | 职责 |
|---|---|
| `PortalRenderHook` | `RenderLevelStageEvent`（`AFTER_TRANSLUCENT_BLOCKS`）：画门框、画跨维度高度场网格、摆虚拟相机重入 `renderLevel` |
| `ClientPortalCache` | 两份门列表：`SYNCED`（服务端下发的权威数据）与 `LOCAL`（冒烟注入的测试门），`CopyOnWriteArrayList` 因为渲染线程与网络线程都读 |
| `RemoteChunkStorage` | 外来维度的原始区块 NBT，key = `dimension@chunkX,chunkZ` |
| `RemoteTerrainCache` | 外来维度的高度场（`16×16` 的 byte 数组 + 基准坐标） |
| `RemoteLevelCache` | 探针：尝试构造不挂在真实连接上的 `ClientLevel`，结果写 `lastResult` 供 harness 断言 |
| `ClientSmokeHarness` | 无头客户端冒烟：关掉阻塞界面、摆洋红塔、tick 300 断言、写标记文件 |

渲染入口只有一个事件，内部按顺序做四件事：

1. 按 `link.dimA` 过滤出本维度的门，跳过距离 > 128 格和贴面（`signedDistance < 0.75`）的；
2. `poseStack` 平移到相机坐标系，用 `RenderType.lines()` 画门框描边；
3. 若 `dimB` 不是当前维度，用 `RemoteTerrainCache` 的高度场画线框网格（顶点经 `RemoteTerrainMath` 映回本维度）；
4. 取第一扇门做透视：算 scissor → 算虚拟相机 → 换相机 → 算斜裁剪投影 → `prepareCullFrustum` → 重入 `renderLevel` → finally 恢复。

整段包在 `try/catch (Throwable)` 里，失败一次就把 `reentrancySupported` 置 false，
后续帧不再尝试 —— 渲染挂掉不该把客户端拖崩。

## 5. 关键设计决策

### 5.1 为什么不用 stencil

1.17+ 的主 framebuffer 只保证 color + depth，**不保证 stencil 通道**。要用 stencil 就得自己建
framebuffer 或改主渲染目标的附件，接着要处理 clear、stencil op、与后处理/光影的交互 —— 成本
远高于收益。

斜近裁剪面的做法是把"门框外全部裁掉"这件事编码进**投影矩阵本身**：

- 不需要任何 GL 状态，不涉及额外缓冲；
- 是纯数学，`ObliqueProjectionTest` 三个用例分别钉住"平面内保留"、"平面外裁掉"、"退化时不动原矩阵"；
- scissor 只作为第二道限制（省 fill rate），即使算错也只影响性能，不影响正确性。

代价是裁剪面必须过门平面，相机贴近门平面时会退化 —— 所以加了"距离 < 0.75 直接跳过"的保护。

### 5.2 为什么重入 `renderLevel` 必须重算 `cullingFrustum`

`LevelRenderer.renderLevel` **不自己算视锥**。它在帧开始时由 `prepareCullFrustum(cameraPos, view, projection)`
准备好 `cullingFrustum`，之后所有区块/实体的可见性剔除都用这一个。

重入时如果什么都不做，用的是主相机的视锥：虚拟相机明明看得见的区块，按主相机判断全被判成
不可见 → **门框里只剩天空**。这个现象特别有误导性，因为它看起来像"区块没加载"，实际是"被剔除了"。

所以顺序必须是：

```
保存主相机 (cameraPos, modelView, projection)
prepareCullFrustum(虚拟相机位置, 虚拟 view, 斜裁剪 projection)
try   { renderLevel(...) }
finally { prepareCullFrustum(保存的主相机参数) }
```

`finally` 里的恢复不能省：主渲染管线后续阶段还在用这个视锥，不恢复会让主场景的剔除也错掉。

### 5.3 为什么跨维度绕开 `ClientLevel`

`ClientLevel` 的构造强依赖 `ClientPacketListener`：远端维度传 `null` 会在 `registryAccess` 上
NPE，而且就算伪造 listener，后面还有 chunk source、实体、光照、tick 一整套要养。硬啃这条
路线会把整个跨维度功能变成一个巨大的、无法分段验证的赌注。

所以把它拆成两个**可以独立验收**的部分：

1. **数据面**：`PortalChunkPayload` 用原版 `ChunkSerializer` 把目标区块序列化发过来，
   客户端存进 `RemoteChunkStorage`。这部分已经验证（25/25 区块往返）。
2. **画面**：`PortalTerrainPayload` 发 `16×16` 高度场，客户端用 `RemoteTerrainMath` 把 B 侧
   顶点映回 A 侧，画成线框网格。

线框网格没有光照和方块细节，但它把"透视几何对不对"和"客户端能不能持有第二个维度"彻底解耦：
前者已经被 4 个 JUnit 钉死（往返可逆、门面中心互映、深度镜像、null 安全），后者是仍然
未完成的探针。后续接 `ClientLevel` 时数据面已经就绪，只需要替换"怎么画"。

这条线的完整链路、为什么跨维度只发地形、以及当前已知的 Y 对齐问题，见第 6 节。

### 5.4 屏幕包围盒为什么自己算 view 矩阵

`RenderLevelStageEvent` 里的 model-view 矩阵**语义不保证是"世界 → 视图"**。实测直接拿它投影
门角，四个角的 `w` 全是负数，包围盒恒为空（于是每帧都走 fallback）。

所以 `PortalScreenBounds` 只用两个确定的东西：相机世界坐标 + 相机朝向，自己构造
`new Matrix4f().rotation(conj(q))`。语义清楚、可单测，也不依赖事件对象的实现细节。

### 5.5 虚拟相机为什么用 ghost `ItemEntity`

`Camera#setPosition` / `setRotation` 是 protected，`Camera#setup(level, entity, ...)` 是 public。
为了不改源码、不引 Mixin，做法是造一个只用于 setup 的 `ItemEntity`：放到虚拟相机位置、设好
yaw/pitch、`setOldPosAndRot()`，然后 `camera.setup(level, ghost, true, false, partialTick)`。
渲染完再 `camera.setup(level, player, ...)` 切回来。

### 5.6 为什么全链路用 double

Sable 位姿是双精度，远距离飞船上门的位置差 1e-3 就会让门框抖动、让斜裁剪面偏移。
所以几何、变换、速度、相机位置一律 `Vector3d` / `Quaterniond` / `Matrix3d`，
**只在提交 GL 矩阵时**降成 float。

### 5.7 事件总线

| 事件 | 总线 |
|---|---|
| `RegisterPayloadHandlersEvent` | MOD（`EventBusSubscriber.Bus.MOD`） |
| `ServerTickEvent` / `ServerStartedEvent` / `PlayerLoggedInEvent` / `RegisterCommandsEvent` | GAME（`NeoForge.EVENT_BUS`） |
| `RenderLevelStageEvent` / `ClientTickEvent` / `ScreenEvent` | GAME |

把 MOD 总线的事件挂到 GAME 上不会报错，只是**永远不会被调用** —— 表现为"包发不出去、收不到"，
没有任何日志。这是 PITFALLS 第 7 条。

## 6. 跨维度地形方案

跨维度的画面不是"在客户端持有第二个世界"，而是"把对侧地形换算回本维度再画"。这条路线是
5.3 的直接后果：`ClientLevel` 那条路无法分段验收，而地形换算的每一步都能单独钉死。

### 6.1 链路

```
服务端                                          客户端
PortalTerrainPayload(维度, baseX/baseY/baseZ, 16×16 高度偏移)
        │                                             │
        └─ handleSubscribe：surfaceYAt 采样 ──────────► RemoteTerrainCache
                                                      │
                                         RemoteTerrainMath.toSourceFrame
                                         （PortalTransform 的逆变换，B → A）
                                                      │
                                         PortalRenderHook：柱子线框（lines）
```

`RemoteTerrainMath` 是唯一知道"B 侧坐标怎么变成 A 侧坐标"的地方，7 个 JUnit 钉死往返可逆、
门面中心互映、深度镜像与 null 安全。渲染侧只把 `columnGeometry` 返回的柱子顶点连成线，
不参与任何坐标推导 —— 几何错和渲染错因此永远分得开。

### 6.2 为什么跨维度只发地形、不发区块

`PortalChunkPayload` 送的是原版 `ChunkSerializer` 的区块 NBT，客户端存进 `RemoteChunkStorage`。
但这份数据只有在"能构造出对应维度的 `ClientLevel`"时才有消费者，而现在构造不出来（5.3）。
跨维度再发区块等于：服务端付出同步生成区块的代价（`getChunk(..., true)` 是阻塞的）、网络上
传几十个区块的 NBT，客户端收下来却没有任何一处代码会读它。

所以 `handleSubscribe` 里按 `sameDimension` 分叉：同维度照发区块（25/25 往返，有 `ClientLevel`
能真正用起来），跨维度只发 `PortalTerrainPayload`。这个分叉是代码里一条显式条件，不是"顺手
跳过" —— 将来接上跨维度 `ClientLevel` 时把条件改成恒真即可，其余不变。

### 6.3 当前已知问题：Y 对齐

地形能画出来，但整片落在门框下方约 16 格，画面上看不见。冒烟标记已经能证明链路是通的：

```
crossDimFrames=224  terrain=2  terrainBox=x[-17,-1] y[-80.9,-74.9] z[6,22]
```

`terrainBox` 有值意味着那 224 帧里确实有顶点被算出来并提交渲染 —— 问题只剩位置。

根因是**两个 Y 来自不同时刻的两次采样**：

| 值 | 来源 | 时刻 |
|---|---|---|
| 门 B 的 Y（`origin.y`，同时被当成 `PortalTerrainPayload.baseY` 下发） | `AeroPortals#createSmokePortal` 从 y=70 往下扫第一块实心方块 | 玩家登录时，一次 |
| 高度场 `heights[i][j]` | `AeroPortalsNetwork#handleSubscribe` 里 `surfaceYAt` 再扫一遍 | 每次订阅请求 |

两次扫描之间目标区块被生成、加载过，结果就不同（下界尤其明显：登录时可能拿到基岩顶 127/128，
下发时约 40）。于是 `h - origin.y` 被夹到 −16，整片地形被压到门平面下方 16 格，而门框只有
3 格高 —— 地形整个掉出画面。

修法方向明确：不在登录时缓存门 B 的 Y，而是在 `handleSubscribe` 里**同一时刻**同时算门 B 的 Y
与高度场（最好直接用同一份扫描结果），让 `delta` 与 `baseY` 同源。改之前必须把"数据通路"和
"位置正确"分开报告：前者已通，后者未通。

## 7. 网络协议

| Payload | 方向 | 触发 | 内容 |
|---|---|---|---|
| `PortalLinkSyncPayload` | S→C | 登录 / 建门 | 全部门定义 |
| `PortalViewSubscribePayload` | C→S | 客户端订阅某扇门 | `portalId` + 区块半径 |
| `PortalChunkPayload` | S→C | 收到订阅 | 维度和区块坐标 + 原版区块 NBT |
| `PortalTerrainPayload` | S→C | 收到订阅 | 维度 + 基准坐标 + `16×16` 高度 byte 数组 |

注册用 `event.registrar("1").optional()`：`optional()` 让"对端没装这个模组"降级成不通信而不是
连接被拒，方便测试环境。

设计文档里的 `PortalStatePayload`（船载姿态同步）与 `PortalEntityPayload`（实体镜像）
**尚未实现**。

## 8. 为未完成部分预留的结构

- `FrameSpace.SubLevel(uuid)` + `PortalFrameProvider`：船载门只差一个 `SubLevelFrameProvider`
  实现，核心包不需要任何改动，也不需要 import Sable 的类。
- `RemoteChunkStorage`：跨维度渲染接 `ClientLevel` 时，区块数据已经在这儿了。
- `AeroPortalsConfig` 的 `maxVisiblePortals` / `nestedRenderDepth`：字段与默认值已定义，
  渲染路径还没有读取。
