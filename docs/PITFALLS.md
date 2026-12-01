# 踩坑记录

每个坑按 **现象 → 根因 → 修法** 记。绝大多数是已经修掉的代码缺陷，留着是为了别踩第二次 ——
其中好几条的"现象"和"根因"几乎没有因果关系，光看报错永远猜不到。五条例外：

- 第 13 条是流程纪律，不是代码缺陷；
- 第 14 条是测试环境问题（"本地世界已存在"≠"CI 的干净世界"），当时按修法改好并重新启用，
  但那份绿只在热世界成立，结论已被第 17 条修正；
- 第 15 条是环境残留，不是代码问题；
- 第 16 条是推理纪律：把"查不到"当成"不存在"，方向会被带偏；它的修法（`setChunkForced`）
  在冷世界下不够，见第 17 条；
- 第 17 条是测试方法论：热世界假绿，删掉 `run/world` 才能复现 CI 的条件。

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
   CI 表现为"一直跑不完"，而日志里没有任何线索。5 个测试方法都写了 `timeoutTicks = 200`
   （其中 4 个生效，跨维度那条停用，见第 17 条）。

**处置（结论已被第 17 条修正）**：那条用例当时按上面第 1 条改好并恢复启用 —— 下界侧改用接近
原点的小坐标（`netherX = 0`, `netherZ = 0`），主动挖出一块 5×5×5 的空气盒子，不再从结构坐标
推导；当时本地连跑 3 次都是 5/5。但那份绿是**热世界**的绿：删掉 `run/world` 之后同一条用例必红，
因为第二个前提（`setChunkForced`）在冷世界下不成立。所以它现在**第三次停用**，GameTest 的生效数
是 **4 个**，不是 5 个。

第 1 条（近原点坐标）依然成立且必须保留：拿结构坐标去强制生成目标维度区块，CI 会卡死十几分钟。
第 2 条（`timeoutTicks`）也依然成立：4 个生效用例都还写着 `timeoutTicks = 200`。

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

**修法**：对落点区块显式 `setChunkForced(cx, cz, true)` 后再查询；断言信息里同时打印
`byId` / 扫描 / `itemEntities` 三个计数，下次失败能直接看出是哪一层没到位。
产品侧不用改：`PortalTeleportService#teleport` 的跨维度分支本来就已经先加 PORTAL 票据。

**修法的边界（后续实测，见第 17 条）**：`setChunkForced` 在**热世界**够用，在**冷世界**（删掉
`run/world`，与 CI 同条件）不够 —— 同一段 `getChunk` + `setChunkForced` 在 200 tick 内仍然看不到
实体落位。所以那条 GameTest 第三次停用。本条结论（"查不到 ≠ 不存在"）依然成立，但不能再把
"有这条修法"当成"跨维度已经被测试兜住"。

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

**被它钉死的实例：跨维度 GameTest 第三次停用。** 证据链（冷世界，与 CI 同条件）：

- 传送服务侧：`changeDimension` 返回非 null 实体，UUID 与坐标都正确 → 跨维度移动确实发生了；
- 目标世界侧：`getEntities().get(uuid)`（byId）0 个，全量扫描 `itemEntities` 也是 0 个；
- 原因：`addDuringTeleport` 把实体放进 `PersistentEntitySectionManager` 的**待插入队列**，
  目标区块进入 entity-ticking 才落位（与第 16 条同一件事）；
- 已经做了但不够：`nether.getChunk(...)` + `nether.setChunkForced(..., true)`，冷世界 200 tick
  内实体仍未落位。

要真验证只剩两条路（都不该临时拍脑袋决定）：a) 驱动目标维度 tick 直到该区块 entity-ticking
（要研究 `ChunkHolder` 的 ticket 等级）；b) 在服务层留一个可断言接缝（如记录最近一次跨维度
移动的结果），不再依赖观察世界实体。在此之前，跨维度"发生没发生"只由服务端逻辑与日志保证，
没有自动化断言。

**顺带一个小坑（同一轮踩到）**：把 lambda 放进三元表达式的分支会有目标类型推断歧义 ——
`cond ? a -> ... : b -> ...` 这种写法编译器推不出唯一的目标类型。写成 `if` 分支返回，
语义一样但推断路径唯一（`client/PortalRenderHook#frameProvider` 的注释里留了这句）。

相关代码：`gametest/PortalTeleportGameTest#testCrossDimensionTeleport`、
`client/PortalRenderHook#frameProvider`。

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
12. 本地绿、CI 红，或用例只在"跑过很多次的机器"上绿 → 第 17 条（先删 `run/world`，用冷世界复跑）。