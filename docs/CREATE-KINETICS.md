# Create 跨传送门动能传输（v1）

> 状态：已实现（2026-12-07）。适用范围：**同维度世界门**；Create 1.21.1 / 6.0.x；NeoForge 21.1.x。

## 1. 结论先说

跨门传动被建模为**刚性联轴器**：两侧传动轴只要轴向匹配，就按 ±1 的倍率同步旋转，
落在**同一个 KineticNetwork** 里——应力、容量、过载全部由 Create 原生逻辑计算，本项目不复制任何一份。

不是齿轮啮合。两个小齿轮隔着门对贴会**同向**转（而不是原生小齿轮的 -1）。
需要齿轮语义请在一侧自己搭。

## 2. 门平面在哪，决定了什么能耦合

PortalFrameBlock#geometryFor 把门平面显式放在门框层**靠玩家一侧的外表面**（整数坐标），
门框整体永远落在 d ∈ [-1, 0]。所以：

| 层 | 含义 |
|---|---|
| d ∈ [0, 1] | 门前那格（玩家走过去的位置） |
| d ∈ [-1, 0] | 门洞本身（1 格厚墙被掏空的那格） |

**平面不会切穿任何方块**，它落在方块边界上；也不存在「顶在门框表面就自动生效」的吸附逻辑。

刚体映射 (u, v, d) → (w - u, v, -d) 把这两层**互换**：

- A 的门前格 ↔ B 的门洞格；
- A 的门洞格 ↔ B 的门前格。

这不是巧合，而是让「轴从一侧穿进去、从另一侧伸出来」看起来是**一根连续的轴**，
和玩家透过门看到的画面一致。若改成「两侧门前格互配」，位置关系是反射（det = -1），
角速度作为赝矢量还要再取一次负号，视觉上会呈镜像。

## 3. 符号与轴向

角速度 ω = speed · ê_axis。刚体旋转 R（PortalTransform#rotationBetween，det = +1）下 ω' = R·ω，于是

    speed' = ω' · ê'_axis = speed · (R · ê_axis) · ê'_axis

点积只可能是 ±1（轴对齐）或 0（轴向不匹配）。0 直接落到 Create 的
getRotationSpeedModifier == 0 语义上，即「不连接」——不强行传播。

| 场景 | R 的效果 | 结果 |
|---|---|---|
| 同向门对 | 绕竖直轴 180° | 轴向同轴，符号取反 |
| 90° 转向门 | 水平轴互换 | 符号 ±1，倍率不变 |
| 横竖门混合 | 90° 旋转 | 同上 |
| 轴向不匹配 | — | 返回 0，不连接 |

## 4. 接入方式：只注入 RotationPropagator 的两个私有静态方法

    getPotentialNeighbourLocations(be)   → 追加「对端格子」，让 findConnectedNeighbour 能查到
    getRotationSpeedModifier(from, to)   → HEAD 短路返回 ±1（isConnected 也走这里）

为什么不注入 KineticBlockEntity#addPropagationLocations / propagateRotationTo：
SimpleKineticBlockEntity、BracketedKineticBlockEntity 等子类可能覆写且不调 super，
注入基类会漏方块。RotationPropagator 的两个方法是所有动能方块（含第三方扩展）的唯一漏斗。

因为连接走的是原生 getRotationSpeedModifier，**不需要**自写 handleRemoved、
不需要同步应力、不需要额外网络。

## 5. 生命周期

| 事件 | 处理 |
|---|---|
| 建门 / 拆门 | PortalLinkManager 的四个变更入口统一调 CreateCompat#onLinksChanged：先抓旧格子、再作废索引、最后对「旧 ∪ 新」格子 detachKinetics() + attachKinetics() |
| 拆轴 | Create 原生 handleRemoved 会遍历含对端的邻居表，自动重算 |
| 对端区块卸载 | CreateBridge#partnerOf 检查 level.isLoaded，未加载就不进候选表；已连的由 validateKinetics 在若干 tick 内 removeSource |
| 对端区块重新加载 | BE 恢复后 attachKinetics 重新传播，链路自愈 |
| 幽灵应力 | 不存在半连接状态：倍率只有 ±1 或 0 |

## 6. 零硬依赖

- libs/create-1.21.1-6.0.10.jar（及 libs/create-jij/ 里从 META-INF/jarjar 解出的
  flywheel / ponder / registrate）**不入 Git**；不存在时 src/createCompat/java 整个源码目录不参与编译。
- neoforge.mods.toml 的 Create mixin 条目由 Gradle 属性 create_mixin_entry 条件展开，
  没有 jar 时连条目都不存在。
- 运行期：CreateMixinPlugin 用 getResource("/com/simibubi/create/Create.class") 探测，
  Create 不在场时整份 create.mixins.json 一条都不应用，CreateCompat#present() 恒为 false。
- **发布 jar 里不含 Create 的 GameTest 类**（jar { exclude 'com/aeroportal/compat/create/gametest/**' }）：
  GameTest 注册是反射式全类加载，方法体里的 ModList 守卫救不了——类一加载就会解析 KineticBlockEntity。

## 7. 验收

| 层 | 内容 |
|---|---|
| 单测 | PortalKineticIndexTest：格子互换、符号、轴向不匹配、跨维度/子层级拒绝 |
| CI 门禁 | 无 Create jar 时 gradlew build + runGameTestServer 全绿 |
| 实机 | CreateKineticPortalGameTest（dev，需 libs/ 有 jar + run/mods 有 Create）：耦合、轴向不匹配、拆门断网 |

## 8. 已知限制

1. **跨维度不支持**。TorquePropagator.networks 是 Map<LevelAccessor, Map<Long, KineticNetwork>>，
   两个 Level 的 BE 进不了同一个网络。v1 直接跳过，不引入有损虚拟源。
2. **Sable 子层级不支持**。子层级方块没有世界 BlockPos，且船在动、映射每 tick 变。
3. Create 版本锁在 6.0.x：注入点用的是私有方法名，主版本变更会在启动时**响亮失败**
   （create.mixins.json 的 required: true），而不是静默失效。
