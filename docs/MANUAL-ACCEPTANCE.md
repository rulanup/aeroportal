# 人工验收清单（manual acceptance）

状态：**待执行**（2026-12-01 编写）。本文档是"照着做就能判对错"的操作单，不是测试报告。

## 0. 为什么还需要人工验收

代码层能自动验证的已经到极限了：

- 口径（主代理给的 CI 数字）：**267 个 `@Test` + 14 个 `@GameTest` 全绿**；
- 本轮按注解静态重数：`src/test` 里 **268 个 `@Test`**（其中 3 个 `@Disabled`，
  全部在 `RenderMathPropertyTest`，每条都注明了"实测不成立"的具体原因），
  `src/main` 的 `gametest` 包里 **14 个 `@GameTest(`**（另外 4 处 `@GameTestHolder` 是类注解）。
  两个数（267 vs 268）不一致，多半是清点时点不同；本文**不用任何一方作为验收依据**。
- 自动化的硬边界（都是已知的，不是本文的猜测）：
  1. `GameTestHelper` 没有构造 `ServerPlayer` 的 API —— **真玩家过门**无法用 GameTest 覆盖；
  2. 也没有骑乘 API —— **骑载具过门**无法覆盖；
  3. 客户端渲染的自动断言只有"门框矩形内洋红像素数 / 框外为 0"这一类，
     它证明"透视真的画了对侧"，不证明"人眼看起来对"（走位、转身、贴面、第三人称、同屏多门都不在内）；
  4. 没有装 Sable 的 CI 环境 —— **船载端到端**（建船 → 船上建门 → 开船过门）一次都没跑过。

证据标记（沿用 [VELOCITY.md](VELOCITY.md)）：
【代码】= 读本仓库源码核对过；【推断】= 由代码推出来、**没有实测**；【未验证】= 明确没数据。

**本文档里所有具体数值都来自代码常量，没有一个来自实测。** 凡是"期望现象"属于推断的地方，都单独标了。

---

## 0.1 搭环境

### 构建

本机不跑 Gradle（并发构建会互相踩），两步走：

```sh
# 本机
pwsh scripts/sync-remote.ps1
# 构建机
./gradlew build
```

产物 `build/libs/aeroportal-0.1.2.jar`。要验真机，把它拖进客户端 `mods/`；
用 `runClient` 的话见下面的开关。

### 世界的干净程度

- **要复现 CI 的条件，先删掉整个 `run/world`**（热世界里的区块状态会让依赖区块的用例假绿，
  见 [PITFALLS.md](PITFALLS.md) 第 17 条）；
- 跑 `runGameTestServer` 之前先删 `run/world/session.lock`（残留会让服务器直接起不来，第 15 条）。

---

## 0.2 四个开关（以及两个必须说清的坑）

| 开关 | 实际效果 | 用在哪 |
| --- | --- | --- |
| `-PsableMod` | 下载 `sable-neoforge-1.21.1-2.0.6.jar` 并复制进 `run/mods`；对 `runClient` / `runServer` / `runGameTestServer` 都生效（`build.gradle` `fetchSable` / `installSableMod`） | 所有涉及船载的验收项（B/C/E） |
| `-PquickPlay=<存档名>` | 加 `--quickPlaySingleplayer <存档名>`（`build.gradle:84-86`）；**存档必须已经存在**，不存在就停在主菜单 | 少点几次菜单，直接进世界 |
| `-PshipSmoke` | 加 `-Daeroportal.shipSmoke=true`（`build.gradle:96-98`） | 见下面坑 ① |
| `-Daeroportal.velocityDebug=true` | `VelocityDiagnostics` 的开关，打开后每次传送打一行 `[velocity] cross ...` | 见下面坑 ② |

另外三个单变量开关（排查用，都只关一件事）：`-PobliqueOff`（关斜裁剪面）、
`-PportalViewOff`（只画门框、不做透视）、`-PcrossDim`（`-Daeroportal.crossDimDemo=true`，
在冒烟里额外建一扇下界门）。

> **坑 ①：`-PshipSmoke` 单独用等于什么都不做。**
> 它只设一个系统属性，而消费这个属性的 `ClientSmokeHarness` 自己还要求环境变量
> `AEROPORTAL_SMOKE=1`（`ClientSmokeHarness#enabled`），并且会在第 300 tick 断言完就
> `minecraft.stop()` 关掉客户端。也就是说它是**CI 冒烟 harness 的一个子场景**，不是"单人游戏里的船载测试模式"。
> 它验证的东西也很窄：用可控 `PortalFrameProvider` 喂两个不同姿态，断言子层级端点的世界几何跟着变，
> 外加一条"恒等 provider 下两次解析必须相等"的反向对照。**它不碰 Sable 的索引、不碰真实 `logicalPose()`、
> 不碰任何真实船** —— 没装 Sable 也能跑绿（代码注释里明确写了这条边界）。

> **坑 ②：`-Daeroportal.velocityDebug=true` 是 JVM 参数，不是 Gradle 属性。**
> `build.gradle` 里**没有**为它接线（它只接了 `obliqueOff` / `portalViewOff` / `shipSmoke` / `crossDim`）。
> `./gradlew runClient -Daeroportal.velocityDebug=true` 设的是 **Gradle 守护进程**的属性，
> `runClient` fork 出来的客户端 JVM 看不到它，日志里不会有任何 `[velocity]` 行。
> 两种可行做法：
> 1. 临时在 `build.gradle` 的 `runs.client` 里加一行（与 `shipSmoke` 同风格）：
>    `jvmArguments.add('-Daeroportal.velocityDebug=true')`；
> 2. 或者不用 `runClient`，直接启动装好 jar 的客户端/整合包进程并带上该参数。
>
> 打开后日志形如（`VelocityDiagnostics#format`）：
> ```
> [velocity] cross entity=<uuid> src=<dim> dst=<dim> p_in=(x,y,z) p_out=(x,y,z) v_in=(x,y,z) v_src=(x,y,z) v_dst=(x,y,z) v_out=(x,y,z) src_v=world dst_v=world
> ```
> 注意 `v_src`/`v_dst` 这次改动之后**恒为零**、`src_v`/`dst_v` **恒为 `world`** ——
> 传送已改成相对语义、不再读参考系速度，那是**定义上的零**，不是降级（`PortalTeleportService.java:238-253`）。
> 这一行真正有用的是 `v_in` 与 `v_out`：`|v_out|` 应当等于 `|v_in|`（`R` 是刚体旋转，不缩放）。

---

## 0.3 怎么建门（两种路径，各自的限制决定了验收怎么做）

### 路径一：门框方块 + 连接器（普通玩家路径）

1. 创造栏 `aeroportal:main` 拿**门框方块**与**传送门连接器**，摆一个竖直矩形门框；
2. 手持连接器右键门框方块 = 角点 A；右键对角那块 = 角点 B（两点必须同一竖直平面，
   同时沿 X 与 Z 错开会被拒绝）；门面尺寸 = 门框**内腔**，外沿 1–21 × 2–21；
3. 第一扇完成 → 提示"已记录，去另一个维度"；**在另一个维度**再完成一扇 → 提示"潜行右键配对"；
4. 潜行右键 = 建门（并清空两扇门的待配对状态）。

> **限制（【代码】）：这条路径建不出同维度门。** 同一维度里完成第二扇门会被当成"重选"，
> 覆盖 `awaiting` 并作废 `fresh`（`PortalFrameBlock#selectCorner`），
> 所以**配对的两扇门必须分属两个不同维度**。
>
> **限制（【代码】）：可见性是不对称的。** `PortalRenderHook` 只渲染 `link.dimA() == 当前维度` 的门
> （`PortalRenderHook.java:129-131`），B 侧只作为"透过 A 看到的远端"存在。而 `buildLink` 把
> **后完成的那扇（`fresh`）当作 A 侧**（`PortalFrameBlock#buildLink` 的 nearSide=second）。
> 于是：**想让"人站在船上就能看见门"，船那扇必须是后完成的那扇。**
> 顺序就是：先去另一个维度选一扇 → 再回船上选船上的门框 → 潜行右键。

### 路径一之二：自由点（三点，任意平面，不需要门框方块）

1. 手持连接器，对着**任意位置**（方块表面或空气）右键 = 第 1 点；
2. 右键第 2 点：两点定宽度，同时按**你此刻的视线**定出门面平面（正对墙 → 那面墙；低头 → 地板）；
3. 右键第 3 点：定高度（沿门面高度方向投影）；
4. 一扇完成 → 换维度再完成一扇 → **潜行右键**配对建门。

```text
手势：右键 = 放点   潜行右键 = 配对/放弃   左键 = 撤销一步   潜行左键 = 全清
```

> **限制（【代码】）：斜门只有"能建出来"，没有真机观感证据。** 数据层与渲染层都支持任意
> 正交基底（见验收项 H），但三点手势本身、半格对齐的落点手感、以及"门内画面在斜面上朝向
> 是否正确"全部没有观测。
>
> **限制（【代码】）：对着门框方块右键仍然走门框路径。** 想在门框方块上放自由点，
> 把准星挪到相邻方块或空气。
>
> **限制（【代码】）：同维度两扇门依旧配不上。** 与门框路径共用 `withCompletedDoor`，
> "同维度 = 重选"的规则没变，所以自由点路径也**只能配跨维度门**。

### 路径二：`/aeroportal` 命令（权限等级 2）

```sh
/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]   # 默认 2×3，facing 必须水平
/aeroportal list                                                          # 每扇一行；跨维度门带 *cross*
/aeroportal remove <短码或前缀>
/aeroportal settarget <短码> <dimension> [x y z]                           # 改 B 的维度（可选改坐标）
```

- `dimA` / `dimB` 可以相同 —— **这是当前唯一能建"同维度门"的方法**；
- 两个端点都是 `PortalEndpoint.world(...)`（`AeroPortalsCommand#create`），
  **没有子层级端点** —— 所以命令也建不出船载门；
- **两个坐标三元组是「两扇门各自的位置」，不是一扇门的两个角点**：每个三元组各自被建成
  一扇 2×3 的门（原点取该方块中心 `+0.5`）。按「两个角点围出一扇门」的直觉去填，会得到
  两扇位置都不对的门。
  `/aeroportal create 100 65 100 88 65 100 north minecraft:overworld minecraft:overworld`
  这句话的意思是：A 门在 (100,65,100)、B 门在 (88,65,100)。

> **结论（影响验收 E）：船载门在当前实现里必然是跨维度门；同维度传送必然发生在两扇世界门之间。**
> 所以要验"同维度不闪回"，动作是"玩家先站上船（拿到 plot 状态）→ 走进一扇**世界门**"，
> 而不是"过船上的那扇门"。依据：`PortalFrameBlock#selectCorner` 与 `AeroPortalsCommand#create`。

---

## 0.4 怎么读 F3

打开 F3 后左上角会多出 **6 行**绿色计数（`PortalDebugOverlay`，画在原版调试文本之上）：

| 行 | 内容 | 用途 |
| --- | --- | --- |
| 1 | `synced portals: N` | 客户端收到几扇门。为 0 说明同步没到，后面全部无意义 |
| 2 | `portals this frame: N (cached M)` | 本帧参与渲染的门数 / 缓存里的总数 |
| 3 | `reentrant frames: N (frames with portals: M)` | 二次渲染成功次数。**不涨 = 透视没在画** |
| 4 | `scissor: x,y WxH` | 本帧门框矩形；出现 `fallback` / `rejected` 就是包围盒不可用 |
| 5 | `cross-dim frames: N terrain box: …` | 跨维度线框地形的帧数与顶点包围盒；`none` = 没画 |
| 6 | `sable direct/fallback: N/M` | Sable 速度来源计数；没装 Sable 时整行显示 `sable: absent` |

> **`SableCompat.describe()` 的 `indexed=` 没有直接出口。** 第 6 行只抠了 `direct=`/`fallback=`，
> 解析失败时才把整串原样显示。要读 `indexed`（索引里当前有几条子层级）只能临时加一行日志——
> 本轮按约束没有改 `.java`。排查"门不跟着船动"时这是**最想看的那个数**，见第 2 节的说明。

---

## 1. 验收项 A：静止的世界门 —— 看穿 / 走过去 / 不卡顿

| 项 | 内容 |
| --- | --- |
| **前置** | 创造模式；同维度世界门一对：`/aeroportal create 100 65 100 88 65 100 north minecraft:overworld minecraft:overworld`（A 在 x=100、B 在 x=88，相距 12 格，两侧都要能站人）；`enableCrossDimension` 保持默认 `true` 或 `false` 都行（同维度不受它影响） |
| **步骤** | ① 站在 A 门前约 4 格、正对门面，F3 打开；② 原地左右小幅移动看画面；③ 直接走进去；④ 过门后转身回看 B 门；⑤ 再走回来 |
| **期望（当前实现应有）** | ① 门框有描边：**每帧第一个被画的门是青色**（`{0.35,0.85,1.0}`）、其余是**红色**（`{1.0,0.35,0.35}`）——`PortalRenderHook.java:148`。注意这个配色反映的是**绘制顺序**（当前帧的第 0 扇），不绑定具体哪一扇门；场景里只有一扇门时它必然是青色；② 门框内看到的是**同一世界的另一处**：真实方块、真实光照（不是线框）；③ 穿门瞬间一次性传送，伴随 `PORTAL_TRAVEL`（音量 0.5、音高 1.0）与 **32 个** portal 粒子（散布 0.5 格）——`PortalTeleportService.java:314-321`；④ F3 第 3 行 `reentrant frames` 在持续增长，第 4 行是一个合理矩形；⑤ 过门后 **10 tick**（0.5 秒）内同一实体不会被再次传送（冷却默认值，`teleportCooldownTicks`）；正常走回去通常已超过这个窗口，所以能正常回穿 |
| **失败典型** | **门内只有描边 + 淡蓝半透明面**（`0x5FF0FFFF` 的占位四边形）→ 重入渲染没生效：先确认没开 `-PportalViewOff`，再看第 3 行是否停在 0、日志里有没有 `portal view render failed, disabling portal pass`（重入失败一次后 `reentrancySupported` 会被永久置 false，**所有门一起失去透视**）。**门内是当前视角的重复画面 / 只有天空** → 虚拟相机或 cull frustum 的问题（[PITFALLS.md](PITFALLS.md) 第 1 条）。**走过去不传送** → 门面是门框**内腔**，命令建的门是 2×3 且以方块中心为原点；确认人是穿过那 2×3 的矩形，而不是贴着门框方块擦过去。**来回连续传送** → 冷却被配成 0。 |
| **已知预期不符** | 每扇门每帧各做一次完整的 `renderLevel` 重入 ⇒ **帧率下降与门数成正比**（上限 `maxVisiblePortals`，默认 4）。这不是 bug，是当前实现的代价（见 [PERFORMANCE.md](PERFORMANCE.md)），"不卡顿"只能做到"单门时无明显掉帧"。 |

---

## 2. 验收项 B：船载门 —— 开船时门跟着船动

| 项 | 内容 |
| --- | --- |
| **前置** | `-PsableMod` 启动；世界里有一艘 Sable 子层级载具（Create Aeronautics 的船）；包里有门框方块 + 连接器；F3 第 6 行**不能**是 `sable: absent` |
| **装配** | 按 0.3 的**顺序**：先去下界（或任意另一个维度）用门框方块完成一扇 → 回主世界，在**船上**完成第二扇 → 潜行右键确认。船那扇是后完成的，因此是 A 侧，人在船上就能看见它 |
| **步骤** | ① 站船上，确认门已建（聊天提示 `linked` + 8 位短码；`/aeroportal list` 该行带 `*cross*`）；② 开船直行；③ 开船转向（左右各转 90°）；④ 开船+转向同时进行；⑤ 下船，从岸边看这扇门 |
| **期望（当前实现应有）** | ①② 门框描边与门内的线框地形**跟着船平移**，与船体保持固定相对位置；③ 跟着**旋转**（门面朝向随船转）；④ 平移+旋转复合时仍贴合；⑤ 从岸边看，门在原地随船移动（门的世界几何由 `frameProvider()` 每帧重算，`PortalRenderHook.java:132-143`） |
| **失败典型** | **门完全不动，停在建门那一刻的位置** → 端点退化成了**世界门**：`Door#endpoint()` 在 `subLevelAt` 查不到时会退回 `PortalEndpoint.world(origin…)`（`PortalFrameBlock.java:156-169`）。**判据很好认**：`/aeroportal list` 里这扇门的坐标会是**几百万量级**（plot 网格坐标），正常船载门存的是船体局部的小数值。根因通常是建门那一刻 Sable 索引里没有这艘船（`indexed` 数为 0 或漏了它）。**门跟着动但一顿一顿/落后半秒** → 索引新鲜度：索引只在"被枚举到"时刷新，`INDEX_TTL_GENERATIONS = 400` 代后条目会被淘汰；看 `describe()` 的 `full=`/`ranged=` 计数与 `indexed`。**门在船上但看不见（只有岸边那扇有画面）** → A/B 侧装配顺序反了（0.3 的限制）。 |
| **判据来源** | `PortalFrameBlock.Door#endpoint`（局部坐标 vs 世界坐标的分叉）、`SableCompat#subLevelAt`/`toSubLevelLocal`、`PortalRenderHook#frameProvider` + `PortalEndpoint#resolve`、`PortalLinkManager#frameProvider`；单测 `SubLevelEndpointResolveTest`、`SableCompatTest`；冒烟的 `ship=` 字段只证明"解析链路读 provider" |
| **无实测依据** | 整个"门真的跟着船动"这一条在仓库里**没有任何一次真机观测**。README 与本文都把它标成未验证。 |

---

## 3. 验收项 C：船载门过门 —— 过门后相对新环境静止

| 项 | 内容 |
| --- | --- |
| **前置** | 验收项 B 通过（船载门确实挂在船上且跟着动）；船在**行进中**；建议同时在客户端命令行加 `-Daeroportal.velocityDebug=true`（见坑 ②） |
| **步骤** | ① 船匀速直行（约 0.2–0.5 格/tick，肉眼可见的"慢速行驶"）；② 站在甲板上，面朝门，正常走过去（不要停、不要跳）；③ 过门后立刻停下，观察 1–2 秒；④ 再重复一次，这次过门后继续往前走两步 |
| **期望（当前实现应有）** | 过门瞬间落到目标门的对应位置，**相对新环境静止**：不出现"被甩出 / 被弹射 / 沿甲板滑走"。速度侧的依据是 `d' = R·d`（`PortalTransform#mapRelativeVelocity`）：站着不走 ⇒ `d = 0` ⇒ 出射 0。日志侧：`\|v_out\|` 应当**等于** `\|v_in\|`（`R` 是刚体旋转，不缩放），且 `v_in`/`v_out` 里**不该出现约一倍船速的量** |
| **失败典型** | **以约 1 倍船速被反向射出 / 冲出静止门** → 参考系速度被重新接回了映射（旧 `mapVelocity` 的"扣掉不存在的量"，见 [VELOCITY.md](VELOCITY.md) 1.6.2 的失败形态表）。**过门后原地不动，船（若有）开走，1 秒后离甲板约 10 格** → 这是**缺携带**，不是速度没继承（[FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 6 节第 3 条）；跨维度时本来就没有"甲板可踩"，落到悬空处会正常自由落体 —— **这不是 bug**。**贴着门面横向滑走** → 优先查落点映射（`mapPosition`）与门的几何，而不是角速度项。**过门后 1 tick 内被吸回原来那条船** → plot 状态残留，见验收项 E |
| **判据来源** | `PortalTeleportService#teleport`（`d' = R·d`、朝向旋转、反馈）、`PortalTransform#mapRelativeVelocity`、`VelocityDiagnostics`；单测 `PortalRelativeVelocityTest`（含 5 条 `legacy*` 反例）、`VelocitySemanticsGameTest`（静态门模长守恒） |
| **无实测依据** | 仓库里**没有**任何一次"真玩家在动的船上过门"的观测。GameTest 用的是 `ItemEntity` 与 `Zombie`，且两侧都是静止世界门。 |

---

## 4. 验收项 D：骑载具过门 —— 人和车一起到对面

这是本轮定下的语义：**乘客跟着载具走，不单独处理**。

| 项 | 内容 |
| --- | --- |
| **前置** | 同维度门一对（`/aeroportal create … minecraft:overworld minecraft:overworld`），两门之间铺一条**贯通的铁轨**（穿过两扇门的内腔）；矿车若干 |
| **步骤** | ① 坐上矿车，用推进铁轨/手动推车让它**匀速**穿过 A 门；② 过门后观察人与车；③ 再试一次"人站在门里、车在旁边"的错位场景；④ 若装了 Sable：在船上放铁轨+矿车，开船后坐矿车过**船载门**（跨维度） |
| **期望（当前实现应有）** | ①② 人和车**一起**出现在 B 门另一侧，人仍在车上，车继续沿轨道走；只发生一次传送（冷却 10 tick）。依据：循环开头的乘客跳过分支（`PortalTeleportService.java:135-142`）——乘客的**载具**在当前扫描盒内时直接 `continue`，由 MC 自己的 `changeDimension` / `teleportPassengers` 带走乘客。③ "载具不在盒内"的乘客走孤儿分支：先 `stopRiding()` 再单独传送（`PortalTeleportService.java:230-232`）。④ 船载场景同理，且 `stopRiding` 会绕开 Sable 对 `ServerGamePacketListenerImpl.teleport(DDDFF)` 的坐标包改写 |
| **失败典型** | **人在原地、车过去了（或反过来）** → 十有八九命中了"孤儿分支"：扫描盒是"门面矩形 **inflate 0.5** 再 **inflate 2.0**"（`boundingBox` + `SEARCH_MARGIN`），快速载具的**中心**可能已经出盒而乘客还在盒内，或反之。把小门/高速组合换成"2×3 门 + 慢速"先排除这一条。**人车一起过去但人被拉回原船 / 位置瞬移** → Sable 的 teleport 包改写没被绕开（`stopRiding` 那一步没生效）。**过门后车停在原地、人过去了** → MC 的载具不迁移（例如载具类型被维度拒绝），日志里 `changeDimension` 返回 null 时不会有任何反馈音在目标侧 |
| **判据来源** | `PortalTeleportService#handleSide` 的乘客分支 + `teleport` 里的孤儿兜底 `stopRiding()`；冷却 `TeleportCooldown`；单测 `TeleportCooldownTest` |
| **无实测依据** | **整条没有测试覆盖**：`GameTestHelper` 没有骑乘 API；`grep stopRiding src/` 只命中那一行生产代码。这一项必须人工做。 |

---

## 5. 验收项 E：同维度传送后不闪回（plot 清理的验收点）

> **这一项验的是一条按反编译推理补的防御，没有任何实测依据。** 机制见
> [VELOCITY.md](VELOCITY.md) 第 9 节；它与"甲板携带"的关系见 [FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 8 节。

| 项 | 内容 |
| --- | --- |
| **前置** | `-PsableMod`；一艘 Sable 船停在**主世界**；一对**同维度**世界门（命令建，见 0.3）。位置安排：船在 A 门附近，人能"上船 → 下船 → 走进 A 门" |
| **步骤** | ① 先**真的上船**并在甲板上走几步（走两三步就够，目的是让移动包给玩家设上 `plotPosition`）；② 下船，走进 A 门（**同一维度**）；③ 过门后站定看 2 秒；④ 对照组：不开船、也不上船，直接走进 A 门 |
| **期望（当前实现应有）** | ② 落到 B 门处后**稳定站住**，不被吸回船、不出现位置瞬移。依据：同维度分支 `teleportTo` 之后立刻 `SableCompat.clearPlotPosition(entity)`（`PortalTeleportService.java:269-271`），把"Sable 记在实体上的 plot 坐标"置空，于是下一 tick 的 `updateSubLevelPosition` 什么都不做。④ 对照组必须与 ② 表现一致（说明清理没有引入副作用） |
| **失败典型** | **过门后 1 tick 内被"吸"回船边 / 位置一下跳回船附近** → plot 没清掉。最可能的原因是**反射没命中**：`clearPlotPosition` 用 `Class.forName("dev.ryanhcode.sable.mixinterface.entity.entities_stick_sublevels.EntityStickExtension")` + `sable$setPlotPosition(Vec3)`，**类名/方法名随 Sable 版本变，失败完全静默**（`catch (Throwable)` 后什么都不做）。确认办法：临时该方法里加一行日志（本轮未改 `.java`），或者断点看是否走到 `invoke`。**传送根本没发生** → 与 plot 无关，回到验收项 A 的排查。**过门后轻轻一顿** → 【推断】清掉之后到移动包重新设上 plot 之间约 1 tick 不在携带里（[FRAME-VELOCITY.md](FRAME-VELOCITY.md) 8.2 的代价）；只在"人仍在同一条船上"时才可能看到 |
| **判据来源** | `SableCompat#clearPlotPosition`（`SableCompat.java:782-797`）、`PortalTeleportService.java:269-271`（同维度）与 `290-295`（跨维度，`changeDimension` 返回非 null 之后） |
| **无实测依据** | ① "真玩家同维度过门会闪回"这件事本身**没有观测记录**，是推理出来的风险；② 反射在当前 Sable 版本上是否命中**无法在本机验证**（只有 companion jar）；③ 清理后的 1 tick 窗口未实测 |

---

## 6. 验收项 F：跨维度传送 —— 目标维度地形

| 项 | 内容 |
| --- | --- |
| **前置** | 一扇跨维度门（`*cross*`），A 侧在主世界、B 侧在下界（或反之）；A 侧是你当前所在维度（否则看不见，见 0.3）；`enableCrossDimension = true`；给客户端足够时间收地形包（订阅只在"发现新门"时发一次） |
| **步骤** | ① 站 A 门前 4–8 格，正对门面；② F3 看第 5 行；③ 走过去；④ 在下界回看 B 门（它此时不是 A 侧，可能根本不可见 —— 这是设计，不是 bug） |
| **期望（当前实现应有）** | ① 门框内是**线框网格**：16×16 列高度场、每列向下画 6 格裙边，颜色随高度变化（`{0.15, shade*0.6, 1.0}` 蓝绿调）——`PortalRenderHook#drawRemoteTerrain`；② **线框只出现在门框矩形以内**（独立 scissor 批次）；③ 地形上沿与门框上沿大致重合（高度场以中位数居中 + 门竖直中心偏移，夹到 ±16，`AeroPortalsNetwork.java:96-122`）；④ F3 第 5 行 `cross-dim frames` 递增、`terrain box` 是一个合理的世界坐标盒（不是 `none`）；⑤ 走过去真的到了下界，落点附近是**真实方块**（因为你真的换了维度） |
| **已知预期不符（重要）** | **跨维度看到的是线框高度场，不是真实方块。** 没有方块贴图、没有光照、没有任何实体（跨维度不镜像实体）。原因见 [ARCHITECTURE.md](ARCHITECTURE.md) 6.2：客户端拿不到对侧 `ClientLevel`，所以只发高度场。另外：① 高度被夹到 **±16 格**，超过的高差会被截断；② 下界的高度采样是"从 y=70 往下扫第一块非空气"，不是 `WORLD_SURFACE`；③ **视野里有多扇跨维度门时，只有最后遍历到的那一扇会画线框**（`PortalRenderHook` 用一个 `crossDimLink` 变量，循环里被反复覆盖，循环后只画一次）——这一条是【代码】读出来的**当前限制**，不是预期行为 |
| **失败典型** | **门内只有描边+蓝面，什么都没有** → 没收到地形包：F3 第 5 行 `terrain=…`/`cross-dim frames: 0 terrain box: none`。依次查：这扇门是不是 A 侧（`dimA == 当前维度`）；客户端有没有发订阅（`ClientPortalSubscription` 只在"新增门"时发、断线清空；冒烟环境 `AEROPORTAL_SMOKE=1` 时 harness 独占订阅）；服务端日志有没有 `sent N chunks + terrain for portal …`。**线框铺满整屏而不是在门框内** → scissor 批次没生效（[PITFALLS.md](PITFALLS.md) 第 4 条那种 `endBatch` 复用问题）。**线框整体偏下/偏上** → 高度基线与门 Y 的对齐（ARCHITECTURE 6.3 记过一次"整片掉到门框下 16 格"）。 |
| **判据来源** | `PortalRenderHook#drawRemoteTerrainClipped`/`drawRemoteTerrain`、`RemoteTerrainCache`、`RemoteTerrainMath`、`AeroPortalsNetwork#handleSubscribe`（size=16、夹 ±16、只发 B 侧且只在"B 维度 == 玩家维度"时发区块）；单测 `RemoteTerrainMathTest`、`PayloadCodecTest` |
| **无实测依据** | "上沿与门框上沿重合"这条**在 CI 里是像素/包围盒断言过的**（`terrainBox` y 与门框 y 上沿相等），但它来自无头软光栅环境；**真人视角下的观感未验证**。 |

---

## 7. 验收项 G：多扇门同时在视野里，是否都能看穿

| 项 | 内容 |
| --- | --- |
| **前置** | 同一维度建 3–4 扇门（命令建，A 侧都在当前维度），间距 6–10 格，全部在视野内；每扇门与相机距离 < **128** 格（`MAX_RENDER_DISTANCE`），相机到门面距离 ≥ **0.75** 格（否则贴面保护会跳过该门） |
| **步骤** | ① 站远处，让 3–4 扇门同时出现在画面里；② 转头，让门进出视野；③ 走近其中一扇到贴脸（<0.75 格）；④ `/aeroportal remove` 掉其中一扇再看 |
| **期望（当前实现应有）** | ① 每扇门各画一次透视，**第一扇青色描边、其余红色**；F3 第 2 行 `portals this frame` 等于视野内符合条件且不超过 `maxVisiblePortals` 的门数；第 3 行 `reentrant frames` 每帧增长约等于门数；② 门进出视野时计数跟着变，不残留上一帧的画面；③ 贴脸那扇被跳过（只剩描边，没有透视）——这是**贴面保护**，不是 bug；④ 删门后计数立刻下降 |
| **失败典型** | **只有第一扇有画面，其余只有描边** → 命中 `maxVisiblePortals`（默认 4）；或某次重入抛异常把 `reentrancySupported` 永久置 false（日志 `portal view render failed`），此时**所有门**都没透视。**第二扇门里是第一扇的画面** → `MultiBufferSource` 消费者被跨门复用（每扇门必须重新 `getBuffer`，[PITFALLS.md](PITFALLS.md) 第 4 条）。**门内画面全黑/天空** → 虚拟相机落到门背面或 cull frustum 没重算（第 1 条）。**帧率随门数线性下降** → 已知代价，见验收项 A 的"已知预期不符" |
| **判据来源** | `PortalRenderHook#onRenderLevel` 的循环（`drawn`/`maxPortals`/跳过条件）、`PortalScreenBounds#compute`、`renderPortalView` 的 `finally` 恢复；单测 `PortalScreenBoundsTest`、`PortalSurfaceRendererTest`、`RenderMathPropertyTest`（3 条 `@Disabled` 就是"实测不成立"的渲染数学假设） |
| **无实测依据** | "多门同时看穿"只在 harness 里以 3 扇门同步（`synced=3`）+ 单门像素断言间接覆盖过；**同屏 4 扇都要有画面对**没有专门观测。 |

---

## 7.5 验收项 H：自由点建门 + 斜着放的门（任意平面）

| 项 | 内容 |
| --- | --- |
| **前置** | 创造模式；两把连接器（主手一把即可，但配错时要能重来）；一个空场地（悬空或平地上方都行，**不需要任何门框方块**） |
| **步骤** | ① 正对一堵墙，右键点两下（同一水平高度、相距 3 格）→ 提示"宽度 3.00，点第三点定高"；② 向上点第三点 → 提示"已记录"；③ 换维度再这样建一扇 → 潜行右键配对；④ 回到第一扇，站远一点观察门内画面；⑤ **斜着放**：低头 45° 对着地面/墙的斜向棱边点前两点，第三点向上 → 得到一扇斜面门；⑥ 左键一次（撤销一个点）、再潜行左键（全清），观察提示 |
| **期望（当前实现应有）** | ① 每一下点击都有聊天反馈，第 1/2/3 点分别提示坐标、宽度、完成；② 门建好后 `/aeroportal list` 多一条，F3 第 1 行 `synced portals` 加一；③ 6 米外的门内能看到对面维度地形（跨维度时是线框地形，验收项 F）；④ 斜门也能建出来，门面矩形贴合你点的三点；⑤ 左键撤销时**不挖掉方块**（手持连接器且有选点时左键只撤销）；⑥ 视线几乎沿着两点连线点第二下 → 提示"视线几乎沿着这条边"，而不是静默失败 |
| **失败典型** | **点了没反应** → 客户端没发 `PortalSelectPointPayload`（`Item#use` 只在该路径发）或服务端判了距离（看日志 `dropped a portal point … too far`）；**一次点击进了两步**（跳过某个点）→ `startPrediction` 重放了包，但服务端有"同点不推进"的守卫，若仍然发生说明 `useOn` 没返回 consumable；**潜行右键没反应** → 确认是否走到了 `useOn`（[PITFALLS.md](PITFALLS.md) 第 23 条）；**门建出来但进不去/画面在背面** → 法向符号（`PortalPlaneMath#fromTwoPointsDetailed` 的符号归一）或渲染端选边，参见验收项 A 的失败典型 |
| **判据来源** | `PortalPlaneMath`（纯函数：平面推导、越界与退化拒绝）、`PortalPointSelection`（三次点击状态机）、`PortalConnectorItem#use/useOn`（客户端射线 + 发包）、`PortalSelectPointPayload`（协议）、`PortalLinkBuilder#recordDoor/confirm`（与门框路径合流）；单测 `PortalPlaneMathTest`（16 条，含 500 组随机基底往返）、`PortalConnectorStateTest`（自由点状态与撤销）、`PayloadCodecTest`（选点包编解码） |
| **无实测依据** | 这整条路径**没有进过游戏**：三点手势的落点手感、半格对齐观感、斜门内画面朝向、左键拦截挖掘的客户端表现，全部待观测 |

---

## 8. 判据来源总表（每条验收项对应到代码）

| 验收项 | 主要代码位置 | 相关自动化覆盖 |
| --- | --- | --- |
| A 世界门看穿/过门 | `PortalRenderHook.java:125-188`、`PortalTeleportService.java:100-170`、`playTeleportFeedback` | `PortalTeleportGameTest`、`PortalScreenBoundsTest`、`PortalSurfaceRendererTest`、客户端 xvfb 像素断言 |
| B 门跟着船动 | `PortalFrameBlock.Door#endpoint`、`SableCompat#subLevelAt/toSubLevelLocal`、`PortalEndpoint#resolve`、`PortalRenderHook#frameProvider` | `SubLevelEndpointResolveTest`、`SableCompatTest`、`PoseSableConversionTest`、冒烟 `ship=` |
| C 船载门过门 | `PortalTeleportService#teleport`、`PortalTransform#mapRelativeVelocity`、`VelocityDiagnostics` | `PortalRelativeVelocityTest`、`VelocitySemanticsGameTest`（**纯数学 / 物品实体**） |
| D 骑载具过门 | `PortalTeleportService.java:135-142`（乘客跳过）、`230-232`（孤儿 `stopRiding`） | 无（`GameTestHelper` 无骑乘 API） |
| E 同维度不闪回 | `SableCompat#clearPlotPosition`、`PortalTeleportService.java:269-271`/290-295 | 无（反射路径、需要真 Sable + 真玩家） |
| F 跨维度地形 | `PortalRenderHook#drawRemoteTerrain`、`AeroPortalsNetwork#handleSubscribe`、`RemoteTerrainMath` | `RemoteTerrainMathTest`、`PayloadCodecTest`、xvfb `terrain=`/`terrainBox=` |
| G 多门同屏 | `PortalRenderHook#onRenderLevel` 的循环与上限 | `ClientPortalCache` 同步计数、`ClientPortalSubscriptionTest` |
| H 自由点 / 斜门 | `PortalPlaneMath`、`PortalPointSelection`、`PortalConnectorItem#use/useOn`、`PortalSelectPointPayload`、`PortalLinkBuilder` | `PortalPlaneMathTest`、`PortalConnectorStateTest`、`PayloadCodecTest`（**全是纯函数/编解码，没有任何游戏内观测**） |

---

## 9. 如果现象不对，先看什么

| 现象 | 先看（按顺序） | 再看 |
| --- | --- | --- |
| 门根本不显示 | F3 第 1 行 `synced portals`：为 0 说明门列表没同步（服务端 `/aeroportal list` 有没有？建门后有没有 `syncTo`） | 门的 A 侧维度是不是你当前所在的维度（只渲染 `dimA == 当前维度`）；距离是否 >128；相机是否贴面 <0.75 |
| 门显示了但不跟着船动 | `/aeroportal list` 该门的坐标量级：**几百万 = 退化成了世界门**（建门时 `subLevelAt` 没查到船） | `SableCompat.describe()` 的 `indexed=`（当前没有直接出口，需临时加日志）与 `full=`/`ranged=`；F3 第 6 行是不是 `sable: absent`（压根没装 Sable） |
| 过门被弹射/被甩出 | 先开 `-Daeroportal.velocityDebug=true`（注意它是 JVM 参数），对比 `v_in` 与 `v_out`：`\|v_out\|` 应等于 `\|v_in\|`，且不该出现约一倍船速的量 | 若 `v_out` 里多出船速 → 参考系速度被接回了映射（[VELOCITY.md](VELOCITY.md) 1.6.2）；若是"反方向约一倍船速" → 同一处的"反向射出"形态 |
| 过门后站住、环境开走（离甲板越来越远） | 这是**缺携带**，不是速度问题（[FRAME-VELOCITY.md](FRAME-VELOCITY.md) 第 6 节第 3 条） | 确认目标侧是不是同一艘船 / 目标门是否悬空；跨维度落点悬空时会正常自由落体 |
| 过门后 1 tick 被吸回原船 | 先确认这**是不是同维度传送**（跨维度天然安全）；是的话查 `clearPlotPosition` 的反射是否命中（类名/方法名随 Sable 版本变，失败静默） | 见验收项 E 的失败典型 |
| 门内只有描边+淡蓝面，没有画面 | F3 第 3 行 `reentrant frames` 是否在涨；日志有没有 `portal view render failed, disabling portal pass` | 是否开了 `-PportalViewOff`；`nestedRenderDepth` 是否被配成 0（0 等于只画门框） |
| 跨维度门内什么都没有 | F3 第 5 行 `cross-dim frames` / `terrain box`；服务端日志 `sent N chunks + terrain for portal …` | 订阅是否发过（`ClientPortalSubscription` 只在"新增门"时发一次、断线清空；`AEROPORTAL_SMOKE=1` 时 harness 独占）；这扇门是不是 A 侧 |
| 跨维度线框铺满整屏 | scissor 批次（F3 第 4 行矩形是否合理） | 是不是 `MultiBufferSource` 消费者跨批次复用（[PITFALLS.md](PITFALLS.md) 第 4 条） |
| 同屏多门只有第一扇能看穿 | F3 第 2 行门数是否 ≤ `maxVisiblePortals`（默认 4） | 第 3 行是否停止增长（重入失败被永久禁用）；每扇门是否都重新取了 `getBuffer` |
| 门里画面是"当前视角"的重复 | 虚拟相机 / 斜裁剪（`-PobliqueOff` 对照） | cull frustum 是否重算（[PITFALLS.md](PITFALLS.md) 第 1 条）；`PortalCameraMath#virtualCamera` 返回 null 时画面会静默不画 |
| 走过去不传送 | 门面是门框**内腔**：确认穿过的是内腔矩形而不是门框方块 | 冷却（默认 10 tick）；`enableCrossDimension=false` 时跨维度门只记一条 WARN 且**同维度仍可用**；扫描盒只有门面外扩约 2.5 格 |
| 骑载具过门人车分离 | 扫描盒（门面 inflate 0.5 → 再 inflate 2.0）是否装得下"载具+乘客" | 换成 2×3 门 + 慢速复现；载具被维度拒绝时 `changeDimension` 返回 null，目标侧不会有反馈音 |
| 帧率明显下降 | F3 第 2 行门数：每扇门每帧一次完整 `renderLevel` | 降 `maxVisiblePortals`；关 `-PportalViewOff` 做对照；参见 [PERFORMANCE.md](PERFORMANCE.md)（**那里没有任何实测数字**） |

---

## 10. 这份清单里"完全没有实测依据"的部分（照实列）

1. **验收项 B、C、D、E 整条**：船载门 / 船上过门 / 骑载具 / 同维度闪回修复，
   全部没有真机观测。仓库里能证明的只是"代码写成了这样"与"纯数学/物品实体层面的测试是绿的"。
2. **`clearPlotPosition` 的反射是否命中**：类名与方法名来自对 Sable 2.0.6 的反编译，
   本机只有 companion jar，**无法对着主 jar 验证**；失败是静默的。
3. **`SableCompat.describe()` 的 `indexed` 数**：没有 HUD/命令出口，本文只能建议临时加日志。
4. **真人视角的渲染观感**：所有渲染证据来自无头客户端 + 软光栅 + 固定机位像素断言；
   第三人称、转身、贴面、遮挡、光影（Iris/Oculus）都没验证过。
5. **所有性能数字**：本文没有给出任何实测耗时/帧率，只引用代码常量（128 格、0.75 格、4 扇、10 tick、16×16、±16、32 粒）。
6. **验收项 H 整条**：自由点（三点）建门与斜着放的门只有纯函数与编解码测试；
   客户端射线取点、半格对齐、左键撤销的拦截行为都没有进过游戏。
6. **`-Daeroportal.velocityDebug` 的接线方式**：`build.gradle` 里确实没有对应的 `-P` 开关，
   本文给的两种做法（临时加 `jvmArguments` / 直接带参数启动）都**没有在本仓库验证过**。

---

## 11. 本阶段新增人工验收项：同维配对开关与连接器动态 Tooltip（无实测依据）

> **无实测依据**：以下两项行为仅在纯函数单测与静态代码审查中验证，尚未进游戏客户端实测 ActionBar 提示、潜行右键手感与背包物品 Tooltip 渲染观感。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **I 同维度传送门配对与覆盖开关** | ① 创造模式手持连接器，在主世界用自由点（或门框方块）完成第 1 扇门；② **默认不切换**，在同一维度再完成第 2 扇门；③ 执行**潜行 + 右键**切换模式，观察 ActionBar，并在同一维度再完成一扇门；④ 再次**潜行 + 右键**确认建门；⑤ 在已锁定门 A+B（两门就绪未确认）时再建第 3 扇门 | ② 默认处于**同维重选覆盖模式**，第 2 扇门会覆盖门 A、`fresh` 仍为空；③ 潜行右键后 ActionBar 显示“同维配对模式”，再次潜行右键切回“同维重选覆盖模式”；开启同维配对模式后完成的第 2 扇门进入 `fresh` 并提示可配对；④ 潜行右键成功建立同维度传送门并清空连接器；⑤ 满两门再建第 3 扇门时作废旧的门 A+B，重置为只含第 3 扇门的等待状态 | `PortalConnectorState#withCompletedDoor`、`#withToggledSameDimension`、`PortalLinkBuilder#confirm`；单测 `PortalConnectorStateTest` |
| **J 连接器动态 Tooltip** | 将鼠标悬停在背包/快捷栏中的传送门连接器上，依次检查：空置 → 已选 1 点 → 已选 2 点 → 已锁定门 A（覆盖模式 / 同维配对模式）→ 两扇门已就绪 | 首行（及同维模式行）随 `PortalConnectorState` 动态变化，且下方始终附带 5 条手势说明（右键放点、潜行右键配对或切换模式、左键撤销、潜行左键清空、对着门框右键走旧路径） | `PortalConnectorItem#appendHoverText` / `#appendTooltip`、`zh_cn.json` / `en_us.json`；单测 `PortalConnectorStateTest#tooltipShowsStatusAndFiveGesturesAcrossAllStates` |

---

## 12. 本阶段新增人工验收项：隐藏跨维度加载屏与门面粒子/靠近音效（无实测依据）

> **无实测依据**：以下两项体验优化仅在纯函数单测与静态代码审查中验证，尚未在真机游戏客户端观测跨维度切屏无缝度、原版门对照及多门粒子/音效表现。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **K 跨维度传送隐藏加载屏（兼验原版门不受误伤）** | ① 建一扇主世界 ↔ 下界的跨维度传送门；② 真玩家直接走入该传送门，观察切维瞬间是否弹出 `ReceivingLevelScreen` / `LevelLoadingScreen`；③ 落入下界后（或等待超过 40 tick / 2 秒），立刻走入旁边的**原版地狱门**（或末地门）作对照 | ② 通过 AeroPortals 跨维度传送时，客户端不弹出土块加载界面，直接切入目标维度；③ 抑制窗口触发一次即清零（且最多 40 tick 超时自动清零），紧接着进入原版地狱门仍正常显示原版加载界面，不被误伤 | `PortalTeleportService#notifySuppressLoading`、`PortalSuppressLoadingPayload`、`LoadingScreenSuppression`、`ClientLoadingScreenHandler#onScreenOpening`；单测 `LoadingScreenSuppressionTest`、`PayloadCodecTest#suppressLoadingRoundTrip` |
| **L 门面持续粒子与靠近环境音提示** | ① 在主世界建 1 扇门（及在 24 格内再建多扇门作负载对照）；② 站在距离门面 25+ 格外观察，再走近到 24 格以内；③ 继续靠近到小于 4.5 格站立 5–8 秒，开启游戏声音观察音效 | ② 超过 24 格不出粒子；24 格以内每 2 tick 在门面矩形范围内均匀撒出少量 `ParticleTypes.PORTAL`，多门同区时受单 tick 全局上限 48 粒约束不无界暴增；③ 小于 4.5 格时低频（每 80 tick / 约 4 秒）播放低音量（`0.15F`）`SoundEvents.PORTAL_AMBIENT`，不会与过门 `PORTAL_TRAVEL` 刺耳叠响 | `ClientPortalEffects#onClientTick`、`#distanceToPortalFace`、`#particlesForFace`；单测 `LoadingScreenSuppressionTest` |

---

## 13. 本阶段新增人工验收项：P4 双向返回门（无实测依据）

> **无实测依据**：以下双向视觉与往返走位在真玩家客户端的观感尚未进游戏实测（服务端活体往返与冷却已在 `Zombie` GameTest 与 JUnit 单测覆盖）。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **M 双向返回门、出口朝向与成对清理** | ① 用连接器（或 `/aeroportal create`）建立一扇跨维度或同维度传送门；② 从 A 侧走入到达 B 侧，观察落点位置、朝向与是否发生往返乒乓；③ 在 B 侧转身回看 B 门面，再走入 B 门返回 A 侧；④ 用 `/aeroportal remove <短码>` 删除其中任意一端，观察另一端与 `/aeroportal list` | ② 到达 B 侧后站在入口外侧、面向出口方向，10 tick 冷却内不会弹回 A 侧；③ 在 B 侧可直接看见透视/线框并走回 A 侧，返回后面向 A 侧外法线、不卡墙也不二次回弹；④ 删除任意一端后，共享同一 `pairId` 的正/反两条 Link 成对清除，客户端同步消失（F3 `synced portals` 归零/减二） | `PortalLink`（`pairId`）、`PortalLinkManager#createPair`/`#removePair`、`PortalLinkBuilder#build`、`AeroPortalsCommand#remove`、`PortalTeleportService`（冷却期跳过检测）；单测 `PortalBidirectionalPairTest`、`TeleportCooldownTest`；GameTest `LivingEntityTeleportGameTest#testZombieCrossesBidirectionalPairWithoutPingPong` |

---

## 14. 本阶段新增人工验收项：同维度近距离/斜门重入渲染防卡死与状态隔离（无实测依据）

> **无实测依据**：已在纯函数单测验证斜视锥有界退出与退化向量回滚，但本整合包（含 Flywheel / Sable / Veil / Create 等）真机创建紧邻双向同维门后的实时帧率与画面表现需进游戏实测确认。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **N 同维度紧邻/不同尺寸斜门重入渲染不卡死** | ① 在主世界紧邻位置（相距 1–2 格、甚至不同尺寸如 `2x1` 与 `1x2` 并呈角度）开启同维配对模式并潜行右键创建双向门；② 正面与斜角观察两扇门门面，走入传出并按 F3 切换实体/区块 Debug 边框或捕获视锥后继续看门 | ① 建门瞬间客户端 `Render thread` 保持流畅不卡死；② 门内透视画面正常且外层半透明/天气/粒子/已捕获视锥不被内层重入覆盖，与 Flywheel/Sable/Veil 共存无状态串扰 | `PortalRenderHook`（`isRenderingPortalView`、`baseProjection` 传入 `prepareCullFrustum`、GL FBO 保护）、`PortalFrustumGuard#offsetBounded`、`FrustumMixin`、`SectionOcclusionGraphMixin`、`LevelRendererMixin`（`PortalLevelRendererState`）；单测 `PortalFrustumGuardTest` |

---

## 15. 本阶段新增人工验收项：FBO 3D 门面深度遮挡、去蓝膜与顶部黑边消除（无实测依据）

> **无实测依据**：已在纯函数单测与 Xvfb 无头烟测验证核心着色器、屏幕空间 FBO 采样、深度遮挡与斜裁剪前推公式，但真实客户端内前景黑曜石柱遮挡、玩家手臂交互、`0.05`–`0.25` 格贴脸不闪断与顶梁零黑边观感需进游戏实测。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **O 3D 门面深度遮挡、默认透明无蓝膜、贴脸不闪断与顶部零黑边** | ① 在主世界用连接器（3 点或门框方块路径）建一对连接至另一处的同维门，在门前 1–2 格处立一根黑曜石柱；② 默认关闭 F3 观察门面：绕柱子左右移动并用第一人称手持物品划过门前；③ 贴近门面至 `< 0.25` 格观察门面是否闪烁；④ 按 F3 打开调试覆盖层再观察；⑤ 观察门内画面顶部与门框内孔边缘 | ② 黑曜石柱与玩家手臂自然遮挡门内画面，无 2D 悬空矩形与蓝天透底，门面 100% 透明无默认蓝膜也无红/青/黄调试线；③ 贴近 `< 0.25` 格走过时无闪断；④ 开启 F3 后重新显示调试边框/半透明指示与黄色中线；⑤ 门面紧贴黑曜石框内孔且门内顶部无黑曜石残留死黑边 | `PortalRenderFrameBuffer`、`PortalRenderShaders`（`portal_draw_fb_in_area`）、`MinecraftMixin`、`PortalSurfaceRenderer#renderFramebufferQuad`（`GL_DEPTH_TEST` + `GL_DEPTH_CLAMP`）、`PortalRenderHook#obliqueProjection`（`+0.08` 法向前推）、`PortalPointSelection#resolveWallAwareLook`；单测 `ObliqueProjectionTest`、`PortalPointSelectionTest`；CI `Client (Xvfb)` |

---

## 16. 本阶段新增人工验收项：内孔零天缝、出口隧道裁剪、门内第三人称自身与双模式 3D 预览（无实测依据）

> **无实测依据**：以下渲染细节与手柄/鼠标建门交互已在纯函数单测验证，尚未在真机客户端内完成实景截帧与操作手感确认。

| 验收项 | 步骤 | 期望（【推断】，无实测依据） | 判据来源 |
| --- | --- | --- | --- |
| **P 门面外扩 0.002 零天缝 & 出口 `+0.52` 无黑曜石隧道** | ① 用黑曜石搭两座闭合门框，手持连接器各右键一次自动绑定；② 绕门框左/右大斜角观察门面与黑曜石立柱接缝，再正视门内顶部/四周 | ② 左右/上下接缝处无任何漏天像素细缝；门内再也看不到对面黑曜石框自身半格厚的"黑曜石隧道" | `PortalSurfaceRenderer#quadCornersWithMargin`（`+0.002`）、`PortalRenderHook#OBLIQUE_CLIP_FORWARD_OFFSET`（`0.52`）、`ObsidianFrameScanner#buildCenteredGeometry`（`+0.5` 中心平面）；单测 `PortalSurfaceRendererTest`、`ObliqueProjectionTest` |
| **Q 门内显示本地玩家第三人称自身 & 防贴脸** | ① 建一对面对面传送门；② 站在两门之间 2–4 格远处观察门内，再贴近门面至 `< 1.0` 格观察；③ 确认第一人称主画面与手持手臂 | ② > 1.0 格时门内完整显示本地玩家第三人称模型（含披风/装备与正常动作）；< 1.0 格贴脸时自动隐藏防穿帮；③ 主画面第一人称视角与手持手臂完全正常 | `PortalRenderContext`、`EntityRenderDispatcherMixin`、`PortalRenderHook`（退出重入后还原 `EntityRenderDispatcher.prepare`）；单测 `PortalRenderContextTest` |
| **R 双模式建门（闭合黑曜石一键激活 + 平面锁定拉框）与 3D 预览** | ① 对准闭合黑曜石门框预览并连续右键两扇门框；② 对准普通墙面/地面右键起点，移动鼠标观察 3D 预览并再右键终点；③ 用空中/方块左键撤销一步 | ① 准星掠过闭合黑曜石框时高亮整数内孔轮廓与外法线箭头，两次右键直接自动双向绑定；② 拉框时角点小立方框、`8×8` 矩形网格、外法线箭头与 ActionBar 提示实时同步，且终边严格共面不歪斜；③ 空中左键也可正常撤销 | `ObsidianFrameScanner`、`PortalPlaneMath#fromDiagonalOnPlane`/`snapOnLockedPlane`、`PortalSelectionCursor`、`ClientPortalCreationPreview`、`PortalConnectorActionPayload`、`PortalConnectorUndoHandler#onLeftClickEmpty`；单测 `ObsidianFrameScannerTest`、`PortalPlaneMathTest`、`PayloadCodecTest` |
