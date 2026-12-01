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
| `WorldFrameProvider` | `PortalFrameProvider` 的唯一实现：世界坐标系恒等姿态，子层级返回 empty（是否可能在场的判断交给 `compat/SableCompat`） |
| `compat/SableCompat` | Sable / Create Aeronautics 的**反射探测层**：只回答「这些类在不在场」，姿态获取仍是占位实现（见 3.2） |
| `block/PortalFrameBlock` | 门框方块：连接器右键采集两个对角角点 → 校验竖直矩形 → 建 `PortalLink`；角点表只存内存 |
| `registry/ModBlocks`、`ModItems`、`ModCreativeTabs` | 门框方块、传送门连接器、`aeroportal:main` 创造页。自注册走 `FMLConstructModEvent` 取 mod 总线（1.21.1 的 `DeferredRegister` 只有 `register(IEventBus)`） |
| `AeroPortalsNetwork` | `RegisterPayloadHandlersEvent`（**MOD 总线**）注册 4 个 payload；处理订阅请求 |

传送分两条路径：

- **同维度**：`entity.teleportTo(x, y, z)` + 直接设 `deltaMovement` / `yaw` / `pitch`
  （LivingEntity 还要同步 `yHeadRot` / `yBodyRot`，否则第三人称视角会歪），然后刷新采样。
- **跨维度**：先在目标位置加 `TicketType.PORTAL` 区块票（半径 3，即落点周围 7×7 区块；否则
  `changeDimension` 落地时区块可能没加载、实体直接掉进虚空），再走
  `changeDimension(DimensionTransition)`，最后丢掉采样（换维度后上一位姿没有意义）。

跨维度还有一层容易被误读的时序：`changeDimension` **不会**当场把新实体放进目标世界。它末尾走
`addDuringTeleport`，把实体放进 `PersistentEntitySectionManager` 的**待插入队列**，等目标区块进入
**entity-ticking** 才真正落位。所以"传送成功"和"查得到实体"是两个时刻：落点区块只是被 `getChunk`
拿到"已加载"时，`getEntities().get(id)` 与全表扫描都返回 0 个，看起来像传送失效，实际是实体还没进世界。
真机上上面那张 PORTAL 票据加上玩家距离就会把区块推进 ticking，产品侧不需要额外动作。测试里没有玩家，
只能自己造 ticking：显式 `setChunkForced(..., true)` 在**热世界**够用，在**冷世界**（删掉 `run/world`，
与 CI 同条件）200 tick 内仍不足以让实体落位 —— 所以跨维度那条 GameTest 已第三次停用
（见 PITFALLS 第 16、17 条）。跨维度"发生没发生"目前只由服务端逻辑与日志保证，没有自动化断言。

搜索范围是门四角的 AABB **外扩 2.5 格**（先 `inflate(0.5)` 补厚度、再 `inflate(2.0)` 搜索边距）；
门本身零厚度，那 0.5 格是为了避免 AABB 退化成一个平面。

传送的可观察副作用就地发出，不新增网络通道：`Level#playSound`（`SoundEvents.PORTAL_TRAVEL`）与
`ServerLevel#sendParticles`（`ParticleTypes.PORTAL`）本身就按玩家可见范围下发，再加一个 S2C 包
只会多一条要维护的路径。

### 3.1 门面矩形取门框内腔

`PortalFrameBlock` 由两个对角角点推出矩形。这里有一个必须踩一次才知道的坑：**门面不能等于门框**。

门框方块是实心的。如果 `PortalGeometry` 的矩形和门框外沿重合，实体要过门就得先穿过门框那圈实心
方块 —— 走不过去，于是 `PortalCrossingDetector` 一次都不会触发，表现为「门建出来了、也画出来了，
就是进不去」。所以宽度和高度都按 `含两端方块数 - 2` 取内腔：

```java
int width = outerWidth - 2;    // 内腔：门框实心，覆盖门框会让实体走不进去
int height = outerHeight - 2;
```

配套的校验也按外沿算（1–21 宽 / 2–21 高），否则内腔会先被减到 0。

另外三个刻意的临时值，都在代码注释里标了 TODO：

- **门 B 沿法向偏移 8 格、且与门 A 同维度**：目标选择还没有输入通道。取法向而不是随便挑一个轴，
  是为了让两侧门面严格平行 —— 变换退化成纯平移，排查时不会把「方向算错」和「目标位置是假的」混在一起；
- **角点只存内存**（`Map<ResourceKey<Level>, BlockPos[]>`）：持久化格式应当跟 `PortalLink` 一起定，
  现在写死一份 NBT 布局，接线时几乎一定返工；
- **建门失败保留角点 A**：失败原因通常是环境性的（存档写不进去、端点非法），换个时刻重试即可，
  没必要让玩家重选两个点。

### 3.2 Sable 兼容层为什么全是反射

Sable 只出现在部分整合包里，且 API 还在变。一旦在 `build.gradle` 里加编译期依赖，本 mod 在没有
Sable 的环境就直接装不上；而 NeoForge 没有能保证签名稳定的「编译期可选依赖」。所以 `SableCompat`
只在运行时用 `Class.forName(name, false, loader)` 探测候选类，探测不到就等价于「不在场」。

`initialize=false` 是刻意的：Sable/Veil 的静态块可能碰 GL 上下文或注册表，探测阶段绝不能触发。
探测过程中的一切 `Throwable` 也都吞掉（没装 / 缺依赖 / 版本不匹配全都等价于「用不了」），
代价是错误细节被隐藏，所以 `describe()` 会把结果原样吐出来供日志与 F3 叠加层排查。

`poseOfSubLevel` 现在恒返回 `Optional.empty()`。真正实现至少要回答三个问题：子层级 id 与运行时
对象的映射、姿态的单位与朝向约定（位置是中心还是原点、四元数是否已归一化）、以及渲染帧里是否
要按 `partialTick` 插值。在这三个问题有答案之前，任何实现都是猜的，猜错的表现是门整体错位或绕错轴。

调用侧已经就位：渲染路径每帧从 provider 取姿态（4.1），传送服务也用 `links.frameProvider()` 解析
端点（本节开头那两条传送路径），两者都只依赖 `PortalFrameProvider` 这个接口。所以 `poseOfSubLevel` 一有真实实现，船载门立刻跟着
船动，其余代码不用改 —— 缺的只有姿态数据本身。

## 4. 客户端层

| 类 | 职责 |
|---|---|
| `PortalRenderHook` | `RenderLevelStageEvent`（`AFTER_TRANSLUCENT_BLOCKS`）：取 frame provider 把端点折成世界几何、画门框、画跨维度高度场网格、摆虚拟相机重入 `renderLevel` |
| `ClientPortalCache` | 两份门列表：`SYNCED`（服务端下发的权威数据）与 `LOCAL`（冒烟注入的测试门），`CopyOnWriteArrayList` 因为渲染线程与网络线程都读 |
| `RemoteChunkStorage` | 外来维度的原始区块 NBT，key = `dimension@chunkX,chunkZ` |
| `RemoteTerrainCache` | 外来维度的高度场（`16×16` 的 byte 数组 + 基准坐标） |
| `RemoteLevelCache` | 探针：尝试构造不挂在真实连接上的 `ClientLevel`，结果写 `lastResult` 供 harness 断言 |
| `ClientSmokeHarness` | 无头客户端冒烟：关掉阻塞界面、摆洋红塔、tick 300 断言、写标记文件 |
| `PortalDebugOverlay` | F3 叠加层：`RenderGuiLayerEvent.Post` 只认 `VanillaGuiLayers#DEBUG_OVERLAY` 这一层，在左上角画 5 行运行时计数 |

渲染入口只有一个事件，内部按顺序做这几件事：

1. 先取 frame provider，把每扇门的端点折成世界几何（`link.a().resolve(frames)` /
   `link.b().resolve(frames)`，见 4.1）；再按 `link.dimA` 过滤出本维度的门，跳过距离 > 128 格和
   贴面（`signedDistance < 0.75`）的，最多处理 `maxVisiblePortals` 扇；
2. `poseStack` 平移到相机坐标系，用 `RenderType.lines()` 画门框描边；
3. 若 `dimB` 不是当前维度，**另开一个 scissor 批次**：先按门框算出屏幕矩形并 `enableScissor`，
   再画 `RemoteTerrainCache` 的高度场线框网格（顶点经 `RemoteTerrainMath` 映回本维度），
   最后在 `finally` 里 `disableScissor`；
4. 取本维度第一扇门做透视：算 scissor → 算虚拟相机 → 换相机 → 算斜裁剪投影 →
   `prepareCullFrustum` → 重入 `renderLevel` → finally 恢复；`nestedRenderDepth` 作为重入守卫，
   默认 1 只画一层。

第 3 步必须独立成批，原因是顺序：描边批次 `endBatch` 之后 scissor 才被打开，地形顶点才提交；
如果混在描边批次里画，整片线框会铺满屏幕 —— 那是「看得见但不真实」的假象，比看不见更难判断。
跨维度地形也因此天然被裁在门框矩形内：`terrainBox` 的 y 上沿与门框上沿重合，超出门口的部分
由 scissor 裁掉。

整段包在 `try/catch (Throwable)` 里，失败一次就把 `reentrancySupported` 置 false，
后续帧不再尝试 —— 渲染挂掉不该把客户端拖崩。

### 4.1 端点几何必须走 frame provider

`PortalRenderHook` 每帧向 `AeroPortals.links().frameProvider()` 取 provider，再用
`PortalEndpoint#resolve` 把端点从它所属的 `FrameSpace` 折成世界几何。取不到 provider 时退回恒等
姿态 `space -> Optional.of(Pose.IDENTITY)` —— 链接管理器在 `ServerStartedEvent` 之后才存在，而客户端
可能在更早的帧就开始渲染；恒等降级与世界坐标门的行为完全一致，所以没有回归。

这里原本写死恒等姿态。那不是"暂时简化"，而是把「门跟着船动」这条路从渲染侧彻底断掉：端点里的
`FrameSpace.SubLevel` 会被当成世界坐标，门永远钉在船出发时的位置，船开走了门还留在原地。改成走
provider 之后，**「船载门跟着船动」的前提已经具备**，剩下的只有姿态数据本身（3.2 的三个问题）。

两点需要留意：

- `resolve` 输出的是**世界几何**，所以这里所有世界坐标判断（128 格距离、0.75 格贴面、屏幕包围盒、
  斜裁剪）在姿态接上之后都不需要再写一套；变的只是几何从哪来；
- 姿态数据要先回答单位与坐标系约定（局部原点还是中心、四元数是否已归一化、渲染帧是否按
  `partialTick` 插值）。猜错的表现是整扇门错位或绕错轴，而不是"完全不显示" —— 那种错误很容易被
  误判成渲染管线的问题。

`frameProvider()` 里还有一个纯语言层面的坑：lambda 放进三元表达式的分支推不出唯一目标类型，
所以那里写成 `if` 分支返回（PITFALLS 第 17 条）。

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

线框网格没有光照和方块细节，但它把「透视几何对不对」和「客户端能不能持有第二个维度」彻底解耦：
前者已经被 7 个 JUnit 钉死（往返可逆、门面中心互映、深度镜像、列几何竖直延伸、null 安全），
后者是仍然未完成的探针。后续接 `ClientLevel` 时数据面已经就绪，只需要替换「怎么画」。

这条线的完整链路、为什么跨维度只发地形、以及 Y 对齐是怎么解决的，见第 6 节。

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
                                         PortalRenderHook：独立 scissor 批次
                                         → 柱子线框（lines），裁在门框矩形内
```

`RemoteTerrainMath` 是唯一知道「B 侧坐标怎么变成 A 侧坐标」的地方，7 个 JUnit 钉死往返可逆、
门面中心互映、深度镜像、列几何竖直延伸与 null 安全。渲染侧只把 `columnGeometry` 返回的柱子
顶点连成线，不参与任何坐标推导；scissor 只决定「画在哪块屏幕上」，不改任何几何。
几何错、位置错、画到框外，因此是三件能分开排查的事。

### 6.2 为什么跨维度只发地形、不发区块

`PortalChunkPayload` 送的是原版 `ChunkSerializer` 的区块 NBT，客户端存进 `RemoteChunkStorage`。
但这份数据只有在"能构造出对应维度的 `ClientLevel`"时才有消费者，而现在构造不出来（5.3）。
跨维度再发区块等于：服务端付出同步生成区块的代价（`getChunk(..., true)` 是阻塞的）、网络上
传几十个区块的 NBT，客户端收下来却没有任何一处代码会读它。

所以 `handleSubscribe` 里按 `sameDimension` 分叉：同维度照发区块（25/25 往返，有 `ClientLevel`
能真正用起来），跨维度只发 `PortalTerrainPayload`。这个分叉是代码里一条显式条件，不是"顺手
跳过" —— 将来接上跨维度 `ClientLevel` 时把条件改成恒真即可，其余不变。

### 6.3 Y 对齐：从「整片掉到门框下 16 格」到「上沿重合」

最初的症状是：地形确实提交了渲染（`terrainBox` 有值、`crossDimFrames` 在涨），但整片落在门框
下方约 16 格，画面上看不见。链路是通的，坏的只是位置。

根因是**两个 Y 来自不同时刻的两次采样**：

| 值 | 来源 | 时刻 |
|---|---|---|
| 门 B 的 Y（`origin.y`，同时被当成 `PortalTerrainPayload.baseY` 下发） | 建门时从 y=70 往下扫第一块实心方块 | 建门时，一次 |
| 高度场 `heights[i][j]` | `AeroPortalsNetwork#handleSubscribe` 里 `surfaceYAt` 再扫一遍 | 每次订阅请求 |

两次扫描之间目标区块被生成、加载过，结果就不同（下界尤其明显：先拿到基岩顶 127/128，
后一次约 40）。于是 `h - origin.y` 被夹到 −16，整片地形被压到门平面下方 16 格，而门框只有
3 格高 —— 地形整个掉出画面。

修法两条，缺一条都还会偏：

1. **高度场以中位数居中，再叠加门的竖直中心**（`round(height / 2)`）。只做「相对门 Y + 夹到 ±16」
   是不够的：若整片地形都比门低 20 格，夹完全是 −16，地形只剩一丝和门框重叠。减去中位数让地形
   跨在门平面上（一半在上、一半在下），相对高差原样保留；
2. **`baseY` 与 `heights` 同源**：`baseY` 直接取门 B 的 `origin.y`，`heights` 是相对它的偏移，
   客户端还原时不会再错位。

现在的实测结果（跨维度演示门，门框 3 格高）：

```
terrainBox = y[-63.9,-56.9]        门框 = y[-59.9,-56.9]
```

上沿 −56.9 与门框上沿重合，超出门框下沿的那 4 格由独立 scissor 批次裁掉，所以画面上看到的是
「门框里一片对侧地形」，而不是整片地形铺在门框外。

剩余限制：高度场是 `byte`，夹取范围 ±16，于是超过 16 格的相对高差会被截断（远处的山会被压平）。
要彻底解决得换 `short` 或分段下发，现在没做 —— 这是已知的精度上限，不是 bug。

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

- `FrameSpace.SubLevel(uuid)` + `PortalFrameProvider` + `compat/SableCompat`：探测层已经在跑
  （能回答「Sable 在不在场」），渲染侧（4.1）与传送侧（第 3 节）也都已经只依赖
  `PortalFrameProvider`，所以船载门只差 `poseOfSubLevel` 的真实姿态数据（外加 3.2 里的坐标与单位
  约定）；核心包不需要改动，也不需要 import Sable 的类。
- `RemoteChunkStorage`：跨维度渲染接 `ClientLevel` 时，区块数据已经在这儿了。
- `PortalFrameBlock#TEMP_TARGET_OFFSET` 与内存内角点表：目标是「玩家指定另一扇门 / 坐标 / 维度」
  的输入通道，一旦有了，门 B 的偏移与角点持久化都要跟着重做。
- `AeroPortalsConfig` 的 `maxVisiblePortals` / `nestedRenderDepth`：**已接进渲染路径**（前者限制
  每帧处理几扇门，后者作为重入守卫）；剩下的缺口是距离分级与可见性缓存，不是这两个开关。
