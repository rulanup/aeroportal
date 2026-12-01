# 踩坑记录

每个坑按 **现象 → 根因 → 修法** 记。绝大多数是已经修掉的代码缺陷，留着是为了别踩第二次 ——
其中好几条的"现象"和"根因"几乎没有因果关系，光看报错永远猜不到。例外：

- 第 13 条是流程纪律，不是代码缺陷；
- 第 14 条是测试环境问题（"本地世界已存在"≠"CI 的干净世界"）。**它的结论已被第 17 条修正，
  而第 17 条自己又已被后来的修法推翻** —— 跨维度 GameTest 现在用内存 region ticket 复活，
  见第 18 条；
- 第 15 条是环境残留，不是代码问题；
- 第 16 条是推理纪律：把"查不到"当成"不存在"，方向会被带偏。它的**判断部分依然成立**，
  但当时给的修法（`setChunkForced`）是错的，正确修法见第 18 条；
- 第 17 条是测试方法论：热世界假绿，删掉 `run/world` 才能复现 CI 的条件。**方法论保留，
  它当时推导出的"这条测试只能停用"的结论已被第 18 条推翻**；
- 第 18 条把第 14/16/17 条关于跨维度 GameTest 的结论一起收口；
- 第 19、20 条是集成纪律：接完一条链路不等于接完，以及"外部坐标系的坐标不能直接当自己的坐标"；
- 第 21 条是纯语言层面的坑（注解被字段吃掉）；
- 第 22 条是第 20 条的镜像：**已发现的未修复缺陷** —— 局部坐标被当成世界坐标用。

## 1. 重入渲染后，门框里只剩天空

**现象**：透视渲染报告成功（`reentrantRenders` 在涨、没有异常），但门框内就是一片天空，
对侧的方块和地形一个都不出现。冒烟断言因此失败。

**根因**：`LevelRenderer.renderLevel` 不自己算视锥，它用的是帧开始时
`prepareCullFrustum` 预备好的 `cullingFrustum`。重入时如果沿用这个视锥，它仍是**主相机**的：
虚拟相机明明看得见的区块，按主相机判断全被判成不可见，剔除得干干净净。

最坑的地方是它看起来像"区块没加载"或"虚拟相机位置算错了"，实际上区块都在、相机也对，
只是被剔了。

**修法**：重入前用虚拟相机重算视锥，`finally` 里恢复主相机参数：

```java
minecraft.levelRenderer.prepareCullFrustum(virtualPos, view, projection);
try {
    minecraft.levelRenderer.renderLevel(...);
} finally {
    minecraft.levelRenderer.prepareCullFrustum(savedCameraPos, savedView, savedProjection);
}
```

相关代码：`client/PortalRenderHook#renderPortalView`。

## 2. 斜裁剪面完全不生效

**现象**：改了投影矩阵去替换近平面，结果门框外的东西照样画出来，像根本没开；换一种写法
又变成整屏消失。

**根因**：JOML 的矩阵字段命名是 `m<col><row>` —— `m10` 是"第 0 列第 1 行"，不是"第 1 行第 0 列"。
Lengyel 公式写的是 `P[row][col]`，直接照抄成 `m<row><col>` 会把修改落到错误的矩阵元素上。
矩阵是个合法的矩阵，GL 也不报错，只是裁剪切换到了一个无关平面上。

**修法**：按列优先索引写。第三行 = `c - 第四行`，对应 JOML 的
`m02`(`P[2][0]`)、`m12`(`P[2][1]`)、`m22`(`P[2][2]`)、`m32`(`P[3][2]`)。

`ObliqueProjection` 的头注释把这个约定写死了，`ObliqueProjectionTest` 用 `ndcZ` 断言
"平面内保留 / 平面外裁掉 / 退化不改矩阵"三件事，改错索引立刻红。

相关代码：`client/ObliqueProjection`。

## 3. JOML 的 add / mul 是原地修改

**现象**：算过一次变换之后，源向量被悄悄改掉了；后面再用同一个对象算出越来越离谱的结果
（典型表现：门的位置每帧漂移几厘米，或者法向慢慢偏斜）。

**根因**：`Vector3d` 的 `add` / `sub` / `mul` / `normalize` 和 `Matrix4f` 的 `mul` 都是
**原地修改并返回 this**，不是纯函数。写成 `a.add(b)` 之后 `a` 已经变了。

**修法**：调用方显式复制 —— `new Vector3d(v).sub(...)`、`new Matrix4f(a).mul(b)`、
`new Vector3d(axisW).cross(axisH, new Vector3d())`。

record 的构造器里一律做防御性拷贝（`PortalGeometry`、`Pose`、`FrameVelocity`、
`PortalEndpoint` 都这么做），否则传入的 `Vector3d` 被外部继续修改会破坏不可变假设。
`PortalGeometry.normal()` 每次返回新对象也是同一个原因。

## 4. `RenderType.lines()` 缺 `setNormal` 会崩

**现象**：画门框时客户端崩溃 / 顶点格式校验失败。

**根因**：`RenderType.lines()` 的顶点格式是 `POSITION_COLOR_NORMAL`，三个元素一个都不能少。
只写 `addVertex(...).setColor(...)` 时缓冲里每个顶点少一个元素，步长和格式对不上。

**修法**：统一一个 `vertex()` 辅助方法，三步齐全：

```java
consumer.addVertex(matrix, x, y, z)
        .setColor(r, g, b, 1.0f)
        .setNormal(nx, ny, nz);
```

门框描边用门法向，跨维度地形网格用 `(0, 1, 0)`（它只是个占位，`lines` 不做光照）。
另外画完必须 `buffers.endBatch(RenderType.lines())`，否则这批线要等到下一次同类型 flush 才出现，
表现为"偶尔有一帧看不到门框"。

相关代码：`client/PortalRenderHook#vertex`。

## 5. `ClientLevel` 构造强依赖 `ClientPacketListener`

**现象**：在客户端构造远端维度的 `ClientLevel`，`registryAccess` 上 NPE；
`RemoteLevelCache.lastResult` 记成 `failed NullPointerException`。

**根因**：`ClientLevel` 的构造函数虽然接受一个 `ClientPacketListener` 参数，但内部并不"容忍 null" ——
它要通过这个 listener 拿注册表上下文。传 null 只是把 NPE 推迟到构造体里面。

**修法**：不在客户端伪造 `ClientLevel`。

- 跨维度画面改用服务端下发的高度场（`PortalTerrainPayload`）+ 客户端线框网格；
- `RemoteLevelCache` 保留成**探针**：失败就返回 `null` 并记录原因，不抛异常，不阻塞渲染；
- 真正的 `ClientLevel` 路线需要伪造连接上下文（chunk source、实体、光照），留作后续。

相关代码：`client/RemoteLevelCache`、`client/PortalRenderHook#drawRemoteTerrain`。

## 6. 客户端 `setPos` / `setYRot` 会被服务端同步覆盖

**现象**：冒烟 harness 在客户端把玩家挪到门前面、转向门，结果下一个 tick 玩家又回到原处，
透视包围盒永远算不出来。

**根因**：客户端玩家位置是服务端状态的副本。本地 `setPos` / `setYRot` 改的只是这份副本，
下一个位置同步包一到就被覆盖。客户端根本没有权限决定自己在哪。

**修法**：定位一律在服务端做：

```java
player.teleportTo(serverLevel, x, y, z, yaw, pitch);
```

冒烟建门 + 摆放相机都放在 `AeroPortals#createSmokePortal`（服务端、`PlayerLoggedInEvent`），
客户端只负责渲染与断言。

相关代码：`AeroPortals#createSmokePortal`。

## 7. payload 注册了但不生效

**现象**：门数据发不出去也收不到，客户端 `synced` 恒为 0；日志里没有任何注册错误，
服务端也"正常"发着包。

**根因**：`RegisterPayloadHandlersEvent` 在 **MOD 总线**上；`@EventBusSubscriber` 的默认
`bus` 是 **GAME 总线**。挂错总线不会报错，只是这个监听器永远不会被调用。

**修法**：注册类显式声明总线：

```java
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
```

其余运行时事件（`ServerTickEvent`、`RenderLevelStageEvent`、`ClientTickEvent`、
`PlayerLoggedInEvent`）仍然在 GAME 总线上，用 `NeoForge.EVENT_BUS` 手动注册或让
`@EventBusSubscriber` 用默认值。

相关代码：`AeroPortalsNetwork`。

## 8. 区块订阅送出去 0 个区块

**现象**：服务端日志 `sent 0 chunks + terrain`，客户端 `remoteChunks=0`。
跨维度目标区块明明存在。

**根因**：`serverLevel.getChunk(x, z, ChunkStatus.FULL, false)` 对**未加载**的区块返回 `null`
（`false` = 不允许同步加载）。循环里每个 `null` 都 `continue`，于是一个都不发。

**修法**：

- 订阅时用 `true` 允许同步加载：`getChunk(cx, cz, ChunkStatus.FULL, true)`；
- 取高度之前还要先 `getChunk(x >> 4, z >> 4)` 强制生成，否则 `getHeight` 对未生成区块返回 0，
  门会被建在基岩底下（跨维度演示门就踩过这个）。

相关代码：`AeroPortalsNetwork#handleSubscribe`、`AeroPortals#createSmokePortal`。

## 9. 场景里多一扇门之后，"取最近的门"假设失效

**现象**：加入跨维度演示门之后，冒烟突然变红：洋红塔不被渲染、像素断言 `inside=0`；
把演示门关掉又恢复。

**根因**：harness 原来按"离玩家最近的门"选目标。门数量一变，选中的门就漂移了 ——
而洋红塔的摆放位置是相对**玩家朝向**算的，两者一对不上，塔就落到了镜像相机看不到的地方
（甚至落在未加载区块里）。

**修法**：把场景确定化，不依赖"最近"这种隐式假设：

- 服务端只造**一扇**同维度门，跨维度演示挪到 `-Daeroportal.crossDimDemo=true` 后面；
- harness 用 `sameDimensionLink()` 按"两侧维度都等于当前维度"显式挑门，挑不到就直接失败
  并打日志，而不是退化成"随便取一扇"。

相关代码：`client/ClientSmokeHarness#sameDimensionLink`。

## 10. 相机贴在门平面上会让软光栅卡死

**现象**：客户端 hang 住直到超时被杀，没有异常栈，日志停在某一帧。
只有用 Mesa 软光栅（`LIBGL_ALWAYS_SOFTWARE=1`）时明显，真实 GPU 上可能只是闪一下。

**根因**：相机到门平面的距离为 0 时，斜裁剪面退化成过原点的平面，投影矩阵分母趋近 0，
视锥彻底退化。软光栅实现会在这个退化矩阵上做极端的三角形遍历，实际表现是卡死。

**修法**：三重保护，缺一不可：

1. 渲染前跳过贴面的门：`abs(signedDistance(cameraPos)) < 0.75` 就不画它的透视；
2. `PortalCameraMath.virtualCamera` 在 `signedDistance <= 0` 时返回 `null`（语义是"这一帧不画"，
   不是失败）；
3. 建门时把相机放到门的**进入侧**、沿法向前移 4 格，而不是放在门平面上。

相关代码：`client/PortalRenderHook#onRenderLevel`、`client/PortalCameraMath`。

## 11. 旋转门的方向差 180°：`Matrix3d` 9 参构造是列主序

**现象**：轴对齐门的传送、透视、速度继承全部正常，测试全绿；但把门旋转 45° 或让两侧门互相垂直后，
穿门后的朝向、速度方向、以及透视画面都绕 `axisH` 多转 180°。

**根因**：JOML 的矩阵字段是 `m<col><row>`（类注释把第一行写成 `m00 m10 m20`），而
`new Matrix3d(a,b,c, d,e,f, g,h,i)` 按字段顺序赋值，等于**前三个参数填第 0 列**。
如果按"向量分量连续"的习惯写成

```java
new Matrix3d(w.x, h.x, n.x, w.y, h.y, n.y, w.z, h.z, n.z)   // 本意：[W H N] 三列
```

实际建出的矩阵是它的**转置**（行为 W/H/N）。于是 `R = D·Sᵀ` 变成 `R = Dᵀ·S`，方向差 180°。

**为什么之前所有测试都没抓到**：轴对齐门两侧基底都是对角阵，单位门又是单位阵，转置是空操作。
只有非对角配对才能区分——而这恰好是本项目的主用例（船载门任意朝向）。

**修法**：不依赖参数顺序，显式设列，让代码自己表达语义。

```java
Matrix3d s = new Matrix3d()
        .setColumn(0, g.axisW())
        .setColumn(1, g.axisH())
        .setColumn(2, g.normal());
```

**配套断言**（缺了它就还会复发）：直接验证 `rotationBetween` 把 src 基底映射成
`W→-W'`、`H→H'`、`N→-N'`，并且必须覆盖**非对角配对**（45° 偏航、互相垂直）与一个对角线对照。
只测"往返恒等"是不够的——转置矩阵同样满足 `RᵀR = I`。

相关代码：`portal/PortalTransform#rotationBetween`、`portal/PortalTransform#basis`、
测试 `PortalTransformRotationTest#rotationMapsSourceBasisOntoDeclaredTargetBasis`。

## 12. 客户端摆方块静默失败：未加载区块上 `setBlockAndUpdate` 返回 false

**现象**：冒烟日志 `pillar placed blocks=0`，随后像素断言报 `inside=0`。门就在旁边、坐标也算
对了，看上去"方块摆上去了"，实际世界一个都没变。

**根因**：`Level#setBlockAndUpdate` 对**未加载**区块直接返回 `false` —— 不抛异常、不打日志。
客户端只加载玩家周围一圈，判据塔摆在门后 25 格，很容易落在还没同步到的区块里。
`ClientSmokeHarness#verifyPillar` 会 warn 一句 `pillar missing`，但那是警告不是失败，
最容易被当成噪声跳过，然后一路在"塔明明摆好了"的错误前提上排查渲染。

**修法**：判据布景一律由**服务端**摆（`AeroPortals#createSmokePortal`，5×5×6 = 150 块
`MAGENTA_CONCRETE`，位置在玩家背后 25 格），客户端只负责渲染与断言；客户端侧只保留
`verifyPillar` 做核对，不承担布置。

相关代码：`AeroPortals#createSmokePortal`、`client/ClientSmokeHarness#verifyPillar`。

## 13. 编辑工具可能静默不生效：改完必须回读文件

**现象**：改完文件接着调试，行为一点没变；回头 `read` 才发现上一次编辑根本没落盘（或只落了
一部分），于是整轮排查都建立在"我以为已经改了"的错误前提上。

**根因**：编辑动作失败时不一定给出可观察的报错，工具返回成功也不等于内容真的写进了磁盘；
同一路径存在多份副本（工作区 / 同步到构建机的目录）时，还容易改到不是正在被读的那一份。

**修法**：改完**必须回读**（整篇或至少改动段落）确认内容真的在文件里，再进入下一步；任何
"已经修好"的结论只能以回读结果为依据，不能以编辑调用的返回值为依据。这一条对文档和代码
同样适用。

## 14. 测试在本地通过 ≠ 在 CI 的干净世界通过

**现象**：本地 `runGameTestServer` 几秒跑完全绿；同一份代码在 CI 上卡住十几分钟，Gradle 侧
既没有输出也没有超时，最后只能手动取消任务。卡住的不是编译，是 `runGameTestServer` 本身。

**根因**：GameTest 会把结构模板摆到极远坐标（本机实测在 -7.2M 附近）。跨维度那条用例用
`absolutePos` 拿到绝对坐标后，跑到下界同一组坐标上强制生成区块 —— 那是一整片从未生成过的极远
区块。本地能几秒跑完，是因为世界早已存在、这些区块已经生成过，`getChunk(..., true)` 基本是
命中缓存；CI 每次都是全新世界，同步生成极远坐标的下界区块要跑完整条地形/群系/结构生成链，
实测超过 13 分钟仍未结束。

**教训（两条，缺一不可）**：

1. **任何会强制生成区块的测试都要把"世界是否已存在"当成变量。** 本地绿只证明"在这个世界上绿"，
   不等于"在干净世界上绿"。要证明后者，就得让测试靠近原点，或先在已预生成区域里做，
   不要直接拿 `absolutePos` 的远坐标去当"目标位置"。
2. **给 GameTest 显式 `timeoutTicks`。** 不写超时的用例卡住时不会失败，只会永远挂着，
   CI 表现为"一直跑不完"，而日志里没有任何线索。5 个测试方法全都写了（4 个 `timeoutTicks = 200`，
   跨维度那条 `300`）。

**处置（后续结论见第 18 条）**：那条用例当时按上面第 1 条改好并恢复启用 —— 下界侧改用接近
原点的小坐标（`netherX = 0`, `netherZ = 0`），主动挖出一块 5×5×5 的空气盒子，不再从结构坐标
推导。中间一度因为"热世界绿、冷世界红"而**第三次停用**（GameTest 生效数掉到 4 个）。
**现在它已经用内存 region ticket 复活，5 个 `@GameTest` 全部生效**，见第 18 条。

第 1 条（近原点坐标）依然成立且必须保留：拿结构坐标去强制生成目标维度区块，CI 会卡死十几分钟。
第 2 条（`timeoutTicks`）也依然成立。

相关代码：`gametest/PortalTeleportGameTest#testCrossDimensionTeleport`。

## 15. GameTest 目录残留 `run/world/session.lock`：服务器直接起不来

**现象**：`./gradlew runGameTestServer` 立刻失败，日志只有一句
`Failed to start the minecraft server`，没有堆栈、没有指向任何测试。看起来像代码编译炸了或
GameTest 批量失败，实际一个测试都没跑到。

**根因**：上一次运行被强杀（超时、Ctrl-C、CI 取消任务）时，世界目录 `run/world/` 里的
`session.lock` 没有正常释放。下一次启动时服务端拿不到世界锁，认为世界正被另一个进程占用，
于是在"启动服务器"这一步就退出了 —— 这一步发生在测试装载之前，所以报错里不可能有任何测试信息。

**修法**：跑之前先删 `run/world/session.lock`（删整个 `run/world/` 也能解决，代价是重新生成世界、
更慢）。CI 上同理：缓存了 `run/` 的流水线在任务被取消之后，下一次很可能直接撞上这个锁。

## 16. "查不到 == 不存在"是错误推断：实体查询返回 0 个 ≠ 传送失效

**现象**：跨维度 GameTest 的断言是"下界里没有出现同一个物品"。当时把能想到的查法都试了 ——
`ServerLevel#getEntities().get(uuid)`（byId）和 `getEntities().getAll()` 全表扫描 —— 都是 0 个
物品实体，看起来就是 `changeDimension` 没把实体送过去。而传送前后没有任何异常。

**根因**：传送其实一直是好的。诊断日志显示 `changeDimension` 返回了非 null 实体、UUID 与目标位置
都正确（`target=(1,64,0.35)`、`oldRemoved=true`）。差的是**目标区块只是"已加载"、还不是"实体
ticking"**：`changeDimension` 末尾通过 `addDuringTeleport` 把新实体放进
`PersistentEntitySectionManager` 的**待插入队列**，等区块进入 entity-ticking 才真正落位。
在那之前两种查询都看不到它 —— `getEntities()` 遍历的是各 section 里**已经就位**的实体。
`getChunk(...)` / `getChunk(..., true)` 只能保证"已加载"，不保证"在 tick"。
真机上由 `TicketType.PORTAL` 票据（半径 3，落点周围 7×7 区块）加玩家距离把它推进 ticking，
测试里没有任何东西替它保证。

**修法（当时的，已被推翻）**：对落点区块显式 `setChunkForced(cx, cz, true)` 后再查询；断言信息里
同时打印 `byId` / 扫描 / `itemEntities` 三个计数，下次失败能直接看出是哪一层没到位。
产品侧不用改：`PortalTeleportService#teleport` 的跨维度分支本来就已经先加 PORTAL 票据。

**为什么这条修法是错的（后续实测）**：`setChunkForced` 会把这格写进 `ForcedChunksSavedData`
**并落盘**，于是下一次跑测试时该区块在服务端启动阶段就被强制加载、早已晋升到 entity-ticking，
测试"本地绿、CI 红"——它自己制造了第 17 条描述的热世界假绿。而且它在**冷世界**（删掉
`run/world`，与 CI 同条件）里也不够：200 tick 内实体仍未落位。

**正确修法是内存 region ticket + 先证明前提**，见第 18 条。本条结论（"查不到 ≠ 不存在"）依然
成立且是本条真正的价值所在。

**教训（主）**：**"查不到"只是"我没看见"，不是"它不存在"。** 遇到"对象不存在"类断言失败，
先确认它到底有没有被加入世界 —— 读那条被调用源码看它怎么加入（这里是 `addDuringTeleport`），
再打日志看返回值（`changeDimension` 返回 null 才是真的没迁成），最后才怀疑产品逻辑。
方向搞反的代价特别高：它会让人去改一段本来正确的传送代码。

**教训（副）**：**读未编译的 Minecraft 源码不要按行号定位。** 同一份反编译产物在不同批次/版本里
行号会漂（这次记录里 `changeDimension` 在 2574、`teleportTo` 在 2771，和实际产物对不上），
按记录的行号跳过去读到的是无关代码，结论自然全错。正确做法是按**内容**搜索（方法签名、
`addDuringTeleport` 这样的关键字），让搜索结果自己报位置。

相关代码：`gametest/PortalTeleportGameTest#testCrossDimensionTeleport`、
`teleport/PortalTeleportService#teleport`。

## 17. 热世界的绿不是绿：删 `run/world` 才能复现 CI 的冷世界条件

**现象**：同一份代码，本地 `runGameTestServer` 几秒跑完全绿，CI 上却红；跨维度那条用例反复
"本地过、CI 挂"。更糟的是它绿的时候看起来毫无破绽 —— 断言、超时、坐标全都对。

**根因**：`run/world` 是**持久世界**。跑过一次之后，目标维度那些区块已经生成、已经在 tick，
实体落位、实体查询、高度场采样全部走在热缓存上。CI 每次都是全新世界，同一个动作要现生成区块，
于是"世界状态"变成了隐藏输入：本地绿只证明"在这个世界上绿"。

**修法（本轮最重要的方法论）**：要复现 CI 的冷世界条件，**先删掉
`~/MCDev/aeroportal/run/world` 再跑 `runGameTestServer`**。删完之后此前一直"绿"的用例立刻红，
迭代速度也从 5 分钟一轮 CI 变成几十秒一轮本地。

**纪律**：**任何依赖目标维度区块状态的测试，必须用冷世界验证过才算数。** 热世界通过不构成证据；
凡是断言里出现"另一个维度的实体 / 区块 / 高度"，默认它需要冷世界复跑一遍。

**当时被它钉死的实例：跨维度 GameTest 第三次停用。** 证据链（冷世界，与 CI 同条件）：

- 传送服务侧：`changeDimension` 返回非 null 实体，UUID 与坐标都正确 → 跨维度移动确实发生了；
- 目标世界侧：`getEntities().get(uuid)`（byId）0 个，全量扫描 `itemEntities` 也是 0 个；
- 原因：`addDuringTeleport` 把实体放进 `PersistentEntitySectionManager` 的**待插入队列**，
  目标区块进入 entity-ticking 才落位（与第 16 条同一件事）；
- 已经做了但不够：`nether.getChunk(...)` + `nether.setChunkForced(..., true)`，冷世界 200 tick
  内实体仍未落位。

**停用这个结论已经被第 18 条推翻** —— 当时判断"只剩 a) 驱动 tick 或 b) 留服务层接缝两条路"，
而 a) 那条其实可以做到：用内存 region ticket 把落点区块推到 entity-ticking，再用一个探针实体
把"前提确实成立"证明出来。方法论（冷世界才算数）保留，结论（只能停用）作废。

**顺带一个小坑（同一轮踩到）**：把 lambda 放进三元表达式的分支会有目标类型推断歧义 ——
`cond ? a -> ... : b -> ...` 这种写法编译器推不出唯一的目标类型。写成 `if` 分支返回，
语义一样但推断路径唯一（`client/PortalRenderHook#frameProvider` 的注释里留了这句）。

相关代码：`gametest/PortalTeleportGameTest#testCrossDimensionTeleport`、
`client/PortalRenderHook#frameProvider`。

## 18. 跨维度 GameTest 复活：内存 region ticket + 先证明前提

**现象**：同一条跨维度用例"本地绿、CI 红"反复横跳，最后被判定为只能停用（第 16、17 条）。

**根因（重新拆开看）**：真正要解决的问题只有一个 —— **让落点区块进入 entity-ticking**，而且
**不能污染磁盘**。当时的两个候选都被判死：`setChunkForced` 会落盘（污染下一次运行），
"留服务层接缝"要改产品代码。第三条路没被考虑：**只在内存里生效的 region ticket**。

**修法（三件事，缺一不可）**：

1. **用 `addRegionTicket` 而不是 `setChunkForced`。** 等级算术是
   `byStatus(FULL) - distance = 33 - distance`；`ChunkLevel.isEntityTicking` 的阈值是 `<= 31`，
   所以 `distance = 2` 刚好够（`distance = 3` 会多要一圈 7×7 的区块生成，冷世界里纯属白花钱）。
   票据只在内存里，进程退出即消失，不会像 `ForcedChunksSavedData` 那样把下一次运行变成热世界。
2. **票据类型自己造，别用 `TicketType.PORTAL`。** `PORTAL` 自带 300 tick 超时，与用例的
   `timeoutTicks` 同量级，"预热好了没有"就变成时序问题。`TicketType.create(name, comparator)`
   的两参重载把 **timeout 传 0**（永不过期）。比较器必须与 `TicketType.PLAYER`/`FORCED` 一致用
   `ChunkPos::toLong` —— 票据集合是 `SortedArraySet`，同一个 key 比较不稳定就会被当成两个条目。
3. **先证明前提，再跑断言。** 在落点区块里放一个**探针实体**（与门搜索盒无交集，用不同物品
   杜绝合并），它可见 ⇔ 该区块确实 entity-ticking ⇔ 之后传送过去的实体必然同样可见（同一条
   插入路径）。探针在 `PRIME_DEADLINE_TICKS` 内不可见就直接失败，并打印 `ticketLevel` /
   `tickingChunk` / `entityTickingFutureDone` —— 这是**环境前提失败**，不是产品判定，两者必须
   在失败信息里能分辨。

**为什么"先证明前提"比"多等几 tick"重要**：等待式测试在前提不成立时会一路等到全局超时，
失败信息里只有一句"超时"，无法区分"票据没生效"、"区块没晋升"、"晋升了但实体索引没更新"——
这三种情况的修法完全不同。

**纪律**：**不要用会落盘的 API 解决测试里的加载问题。** 判断标准是"这个副作用会不会改变下一次
运行的环境"；会，就必须换成纯内存手段，否则测试自己就变成了第 17 条那个假绿来源。

相关代码：`gametest/PortalTeleportGameTest#testCrossDimensionTeleport`。

## 19. 只接了消费端：链路全通，但没有任何东西会产出这份数据

**现象**：渲染、传送、速度三条链都改好了 —— 每帧向 frame provider 取姿态、传送时按参考系
换算速度、端点支持 `FrameSpace.SubLevel`。**编译通过、单测全绿、GameTest 也绿**，但整条船载
能力等于零：`PortalEndpoint.onSubLevel` 在整个仓库**零调用方**，建门永远走
`PortalEndpoint.world`。也就是说，在船上建的门会被记成"一扇位于 plot 极远坐标的世界门"。

**根因**：改造是**自下而上**做的 —— 先把消费端（渲染要几何、传送要姿态）接好，再回头接生产端。
而消费端有一个致命的特性：**它在"没有数据"时也会优雅降级**。`poseOfSubLevel` 返回 empty，
调用方按恒等姿态处理；世界坐标系端点根本不需要姿态。于是"没有任何子层级端点"这件事，
在每一条消费路径上看起来都和"船正好没动"一模一样 —— 不报错、不告警、不降级失败。

**为什么编译和测试都发现不了**：编译器只检查类型，不检查"这条数据有没有人产生"；
单测直接构造 `PortalEndpoint.onSubLevel` 喂给被测代码，等于**替生产端作弊**；
GameTest 建的都是世界门，压根不经过子层级分支。

**修法**：建门入口 `PortalFrameBlock.Door#endpoint(ServerLevel)` 先问 Sable「这个位置属于
哪个子层级」，属于就换算成局部坐标存 `onSubLevel`。

**检查方法（可复用）**：接完一条数据链路后，必须回答一个问题 ——
**"谁会产生这个数据？在哪个函数里？"** 如果答案是"某个还没有的模块"或者"测试里直接构造的"，
那么这条链路就没接完。更硬的判据：对每个新增的"数据种类"（枚举分支、可选字段、可选 payload）
做一次**全仓调用方计数** —— 生产端为 0 就是没接完，不管消费端写得多完整。

**顺带的教训**：优雅降级是好事，但它会让"数据根本没来"和"数据是默认值"变成同一种可观察
状态。凡是关键数据，降级路径上也应当留下可观察痕迹（日志、计数器、调试叠加层字段），
否则缺失会被静默吸收。

## 20. plot 坐标不是局部坐标：直接存会变成几百万的荒谬值

**现象**：在船上建门，建出来的门跑到几百万格之外（或者传送、渲染当场崩）。

**根因**：Sable 把子层级的方块放在 **plot 网格**里，那是一套远离世界原点的坐标。玩家在船上
右键点出来的 `BlockPos` 就是 **plot 坐标**，不是"相对船的位置"。而 `PortalEndpoint` 对
`FrameSpace.SubLevel` 存的是**局部**原点（`resolve()` 会用姿态把它变换回世界）。
把 plot 坐标直接塞进 `localOrigin`，等于让门在船的局部坐标系里站到几百万格外 ——
再经过一次姿态变换，结果依然是几百万格外的荒谬值。

**修法**：建门时先 `subLevelAt(level, pos)` 问出所属子层级，再
`logicalPose().transformPositionInverse(...)` 换算成局部坐标，然后才存。拿不到姿态就**退回
世界坐标**（宁可按世界门建，也不要让已经选完角点的玩家在建门这一步失败）。

**注意实现细节**：`transformPositionInverse` 返回 `Vec3`，而 JOML 没有
`Vector3d(Vec3)` 构造器，必须逐分量构造 —— 这个不匹配在编译期就会暴露，不算坑，但容易在
copy-paste 时写错成 `new Vector3d(vec3.x, vec3.z, vec3.y)` 之类的顺序错误。

**教训（可推广）**：**外部坐标系给的坐标，永远先问"这是哪个坐标系里的"，再决定存不存。**
判断标准很简单：这个数会和哪个坐标系里的数做运算？如果两者不同源，就必须先换算。
"看起来是个 `BlockPos`"不是理由 —— `BlockPos` 只是三个 int，它不携带坐标系。

相关代码：`compat/SableCompat#subLevelAt`、`#toSubLevelLocal`、
`block/PortalFrameBlock#endpoint`。

## 21. 注解被字段吃掉：`@SubscribeEvent` 挂到字段上报"批注接口不适用于此类型的声明"

**现象**：给一个事件处理类加了一个字段之后，编译报「批注接口不适用于此类型的声明」
（annotation type not applicable to this kind of declaration），指向 `@SubscribeEvent`。
但方法签名、参数类型、返回值全都没动过。

**根因**：字段被插在了**注解与方法声明之间**。Java 的注解是修饰它**后面紧跟的那个声明**的，
中间插一个字段就把注解的归属改成了字段：

```java
@SubscribeEvent
private static long lastRefresh;          // ← 注解现在修饰这个字段
public void onServerTick(ServerTickEvent.Post event) { ... }
```

`@SubscribeEvent` 的 `@Target` 只包含 `METHOD`，所以它挂在字段上必然编译失败。报错位置
指在注解行上，看起来像"注解本身写错了"，而真正被改动的其实是下面那几行。

**修法**：把新字段放到**所有带注解的方法之后**，或者至少不要插在注解与方法之间。改完再看一眼
注解下面紧跟的是不是那个方法。

**教训**：注解与它修饰的声明之间**不允许夹任何别的东西**。这条在插入字段、插入 import 附近的
代码块、批量搬方法时都成立 —— 而"编译错误指向注解本身"是一个会把人往错误方向带的现象。

相关代码：`AeroPortals#onServerTick`（`SableCompat.refresh` 的调用点）。

## 22. 坐标只在"产生它的那个坐标系"里有意义：跨维度订阅把 plot 坐标当成世界坐标用

**现象**：船载门建成之后，跨维度/同维度订阅发出去的区块与高度场完全对不上：要么在目标维度
的几百万格外同步生成一片区块（服务端卡住），要么高度场全是 0。

**根因**：`AeroPortalsNetwork#handleSubscribe` 用 `link.b().localOrigin()` 当**世界坐标**算
`ChunkPos` 与 `baseX/baseZ`：

```java
var origin = endpoint.localOrigin();                        // 局部坐标！
ChunkPos center = new ChunkPos((int)(origin.x/16.0), (int)(origin.z/16.0));
int baseX = (int) Math.floor(origin.x) - size / 2;
```

对 `FrameSpace.World` 的端点，`localOrigin` 恰好就是世界坐标，所以这条代码一直是"对的"。
对 `FrameSpace.SubLevel` 的端点它是**船体局部坐标**（原点在船身上），而且建门时还是从 plot 坐标
换算来的 —— 于是"局部原点"与"世界位置"完全是两套数。

**修法**：先把端点解析成世界几何再取位置，例如
`endpoint.resolve(links.frameProvider()).origin()`，而不是直接读 `localOrigin()`。
判据是：**凡是要拿去和世界里的东西（区块、方块、实体）对齐的坐标，都必须来自 `resolve()`**；
`localOrigin` 只允许出现在"这个坐标系内部"的运算里（例如 `PortalEndpoint` 自己的序列化与
`PortalCrossingDetector` 的局部几何）。

**状态**：**已修复**（bc6dac5）。`AeroPortalsNetwork#handleSubscribe` 现在用
`endpoint.resolve(links.frameProvider()).origin()` 取区块中心，再用 `Mth.floor(...) >> 4` 转 ChunkPos。
它和 PITFALLS 第 20 条是同一个根因的两个面 —— 第 20 条是"把外部坐标存进局部坐标字段"，
本条是"把局部坐标当成世界坐标用"；两者都在同一次改动里修掉了。

**教训**：一个字段名叫 `origin` 不代表它是世界坐标。**坐标系必须跟着数值走**：要么在类型上
区分（`PortalEndpoint` 已经用 `FrameSpace` 做到了），要么在每次取值处显式转换。
凡是"从 `PortalEndpoint` 里直接取数再和世界对齐"的代码，都要停下来问一句"这个数在哪个
坐标系里"。

## 23. 潜行右键永远到不了方块的 `useItemOn`：写在里面的"确认配对"是死代码

**现象**：手持连接器、潜行右键门框方块，期望"配对建门"，实际什么都没发生；
在旧实现里更糟 —— 这一下会**清空整把连接器的选点**（那时"右键空气 = 清除"）。

**根因**：原版 `MultiPlayerGameMode#performUseItemOn`（客户端）与
`ServerPlayerGameMode#useItemOn`（服务端）里，方块 `useItemOn` 的调用条件是：

```java
boolean flag1 = player.isSecondaryUseActive() && flag;   // 服务端版本还要求 !doesSneakBypassUse(...)
if (event.getUseBlock().isTrue() || (event.getUseBlock().isDefault() && !flag1)) {
    ... blockstate.useItemOn(...)          // 潜行时整段被跳过
}
...
itemstack.useOn(useoncontext)              // 潜行走的是这里
```

`flag` 来自 `Item#doesSneakBypassUse`，普通 `Item` 的默认实现返回 `false`
（`IItemExtension#doesSneakBypassUse` 的 default 就是 `return false`），
所以**潜行 = 跳过方块交互、直接调用物品的 `useOn`**。
把"确认配对"写在 `PortalFrameBlock#useItemOn` 里的 `if (player.isShiftKeyDown())` 分支，
那段代码一次都不会执行。

**修法**：把潜行语义放到**物品**这一侧（`PortalConnectorItem#useOn` / `#use`），
方块类只保留非潜行路径。现在的分工是：非潜行点门框方块 → 方块 `useItemOn` → 内腔推导；
潜行点任何地方 → 物品 `useOn` → 发确认包。同时**删掉**方块里那段死分支，
并在原位留注释说明它为什么不可能被调到，避免下一个人再把它加回来。

**教训**：`Item#useOn` 与 `Block#useItemOn` 不是"先后两道钩子"，而是**互斥的两条路**
（潜行时前者、非潜行时后者）。任何"潜行 + 右键方块"的操作都必须落在 `Item#useOn` 上；
在方块里判断 `isShiftKeyDown` 是无效的。另一个容易忽略的连带事实：
若 `useOn` 返回 `PASS`，客户端还会继续调 `Item#use`（`Minecraft#startUseItem` 的 fallthrough），
所以"一次点击走了两步"也可能来自这里。

相关代码：`PortalConnectorItem#useOn`、`PortalFrameBlock#useItemOn`、
`PortalLinkBuilder#confirm`。

## 附：冒烟红灯时的排查顺序

1. 看 `run/aeroportal-smoke-failure.txt` 里的第一句异常，比控制台日志精确；
2. `synced=0` → 先怀疑第 7 条（总线），再看服务端有没有 `synced N link(s)` 日志；
3. `bounds=fallback` / `rejected` → 第 5.4 节的 view 矩阵问题，或相机压根不在门的进入侧；
4. `reentrant=0` → 第 1 条（视锥没重算）或第 4 条（顶点格式）；
5. `remoteChunks=0` → 第 8 条（`getChunk` 的 `false`）；
6. 框内有像素但框外也有 → 第 2 条（斜裁剪索引）；
7. `blocks=0` / `pillar missing` → 第 12 条（布景必须由服务端摆）；
8. 改了文件但行为没变 → 第 13 条（先回读确认真的落盘）；
9. `crossDimFrames=0` → 跨维度门没建（`-PcrossDim` 没传）或 `RemoteTerrainCache` 为空；
   `crossDimFrames>0` 但门框里看不到地形 → 看 `terrainBox`：为空说明 scissor 矩形没算出来
   （回到 5.4 节的 view 矩阵问题），有值但位置不对 → 高度场以中位数居中、且有 ±16 的夹取
   （ARCHITECTURE 第 6.3 节），不是渲染失败；
10. GameTest 一条都没跑、只有 `Failed to start the minecraft server` → 第 15 条（先删 `run/world/session.lock`）；
11. 跨维度断言"目标维度里查不到实体"、`byId` 与 `getAll` 都是 0 → **先查第 16 条**（目标区块是否
    entity-ticking），不要先去动传送代码；
12. 本地绿、CI 红，或用例只在"跑过很多次的机器"上绿 → 第 17 条（先删 `run/world`，用冷世界复跑）；
13. 跨维度用例报"探针实体在 N tick 内始终查不到" → 第 18 条。失败信息里已经有 `ticketLevel` /
    `tickingChunk` / `entityTickingFutureDone` 三个字段，按它们区分是"票据没生效"、"区块没晋升"
    还是"晋升了但实体索引没更新"，不要盲目调大超时；
14. 某条能力"代码全写完了、测试也绿，但游戏里完全没效果" → 第 19 条。先数一遍这个数据的
    **生产端**有几个调用方；为 0 就是没接完，不要去查消费端；
15. 建在船上的门跑到几百万格之外 → 第 20 条（plot 坐标没换算成局部坐标）；
16. 编译报「批注接口不适用于此类型的声明」而注解明明没改 → 第 21 条（注解与方法之间被插了字段）；
17. 船载门建好后订阅发出的是几百万格外的区块、或高度场全是 0 → 第 22 条（把 `localOrigin`
    当成世界坐标用了，要先 `resolve()`）。