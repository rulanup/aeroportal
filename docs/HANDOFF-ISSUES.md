# Aero Portals 交接文档 · 三个体验差距（2026-12-02）

> 面向下一个接手的人（或 AI）。本文只写**已核实的现状 + 根因 + 修复方向**，不写猜测。
> 每条都标了证据来源：`【代码】` = 读过源码确认；`【推断】` = 未验证。
>
> 项目：Minecraft 1.21.1 / NeoForge 21.1.249 / Java 21，仓库 `D:\mc-mod\aeroportal`，分支 main。
> 远程构建机：`ssh guili@192.168.1.8`，`JAVA_HOME=~/.sdkman/candidates/java/21-tem`。
> 当前状态：34 个测试类 / 304 @Test / 14 GameTest，Build 与 Client (Xvfb) 全绿，客户端像素 `inside=733 outside=0`。

---

## 问题 1：跨维度传送仍会播放加载动画

### 现状【代码】

`teleport/PortalTeleportService.java:284` 跨维度走的是原版 API：

```java
Entity moved = entity.changeDimension(new DimensionTransition(target, ...));
```

对 `ServerPlayer` 来说，`changeDimension` 最终会让客户端显示 **LevelLoadingScreen（"正在加载地形"）**——那是原版换维度的固有表现，不是我们加的。

### 为什么沉浸式传送门没有【推断，需源码复核】

拿 `docs/IP-PORTAL-CREATION.md` 的结论 + IP 的架构推：

IP 的"另一个维度"在客户端是**用 world wrapper 虚拟出来的**——它把目标维度的区块以自定义 payload 拉进当前客户端世界，
玩家**从来没有真的切换 `ClientLevel`**，所以不存在"加载新维度"这件事，自然不会出加载屏。

我们走的是原版换维度，两个 `ClientLevel` 之间必须加载。

### 修复方向（按代价从低到高）

| 方案 | 做法 | 代价 | 风险 |
|---|---|---|---|
| **A. 只隐藏加载屏** | 客户端监听并进行 `LevelEvent`/屏幕切换时拦截 `LevelLoadingScreen`，或在传送前后短暂屏蔽 | 低，纯客户端 | 玩家会看到"瞬间切换"，观感提升有限但**没有加载条了** |
| **B. 预加载目标区块** | 传送前在目标维度把落点区块推到 `FULL`（用内存 region ticket，**不要用 `setChunkForced`——会落盘污染世界**） | 中，服务端 | 只能减少等待，不能消除切换 |
| **C. 真正的无缝跨维度** | 学 IP：客户端维护"第二维度"的虚拟 Level，传送只切渲染源，不切 `ClientLevel` | **很高**，等于重做 M4c 那一层 | 与现有 `RemoteLevelCache`/`RemoteTerrainCache` 是同一套思路的延伸，但工作量大 |

**建议先做 A**（观感立刻改善、风险最低），把 C 作为长期目标。

⚠️ 注意：`AeroPortalsConfig.ENABLE_CROSS_DIMENSION` 控制是否允许跨维度传送，改渲染路径不要动这个开关。

---

## 问题 2：同维度门配不上（这是 bug，不是设计）

### 根因【代码，已定位到具体行】

`item/PortalConnectorState.java:194`：

```java
public PortalConnectorState withCompletedDoor(PortalDoorGeometry door) {
    if (awaiting == null || awaiting.dimension().equals(door.dimension())) {
        return new PortalConnectorState(null, null, door, null, null);   // ← 同维度：直接覆盖 awaiting
    }
    return new PortalConnectorState(null, null, awaiting, door, null);   // ← 异维度：才进 fresh
}
```

**同维度的第二扇门永远覆盖第一扇**，`fresh` 永远是 `null`，`confirmPair` 里 `first != null && second != null` 永远不成立
⇒ **同维度建门在逻辑上不可能成功**。

### 先排除一个常见的误判【代码】

同维度**传送**逻辑本身是好的，别去那里找 bug。`PortalTeleportService.java:179`：

```java
public static boolean isCrossDimensionAllowed(boolean configEnabled, boolean sameDimension) {
    return sameDimension || configEnabled;   // 同维度恒放行，不受跨维度开关影响
}
```

有 `CrossDimensionGateTest` 打真值表钉住这条。所以"同维度用不了"**只可能卡在建门那一侧**，
也就是下面这个覆盖逻辑，而不是传送判定。

原注释里的设计理由是"同维度重选必须连 fresh 一起丢，否则下次潜行会把新门和过期旧门配到一起"——
这个理由在**门框方块路径**下成立（同维度第二个角点很可能是手滑重选），但**自由点路径下同维度建门是正当需求**。

### 修复方向

需要区分"重选"和"建第二扇门"。三个候选：

| 方案 | 做法 | 评价 |
|---|---|---|
| **A. 显式开关** | 潜行右键第一次 = 开始新配对；用聊天提示告诉玩家当前是"替换"还是"新增" | 实现最简单，但要玩家学 |
| **B. 按物品区分** | 同一把连接器只做跨维度配对；想建同维度门就用**另一个维度的一把** | 反直觉，不推荐 |
| **C. 时间/距离启发** | 同维度且距上一扇门 > N 格 → 认为是新门（保留）；很近 → 认为是重选（覆盖） | 无感，但有"猜错"的情况 |

**推荐 A**：加一个"同维度也允许配对"的状态位，由第三次潜行右键或一个明确手势切换。
关键约束：**不要破坏"同维度重选会作废过期 fresh"的原有保护**，否则会出现"新门和旧门配对"的诡异 bug。

### 验证方式

修好后必须能通过：

1. 同维度建 A、B 两扇门 → 潜行右键 → 门建成，走进去被传送到 B。
2. 同维度建 A、A'（A 附近重选）→ 潜行右键 → **确认是替换而不是三扇门**。

---

## 问题 3：没有 tooltip / 返回门 / 持续粒子

三件事分开看，优先级不同。

### 3.1 物品 tooltip —— 完全没有【代码】

`item/PortalConnectorItem` **没有 `appendHoverText`**，物品栏里悬停只有名字。
而它现在有 5 种手势（右键放点 / 潜行右键配对 / 左键撤销 / 潜行左键清空 / 对着门框右键走旧路径），**不给提示等于让玩家猜**。

修复：`appendHoverText` 里按**当前状态**动态列提示（空手 vs 已选 1 点 vs 已选 2 点 vs 有两扇门）。
参考 `docs/MANUAL-ACCEPTANCE.md` 的手势总表，那里已经把 5 种手势列清楚了。

### 3.2 返回门（双向）—— 不存在【代码】

我们的 `PortalLink` 是**单向配对**：A → B 建成后，从 B 往 A 走不走门。
IP 的做法是**一道门建 4 个实体**（正/反/翻转/翻转反向），见 `docs/IP-PORTAL-CREATION.md` §4。

修复：`portal/PortalLinkBuilder` 里建门时**同时注册反向 Link**。
⚠️ 难点：`PortalRenderHook` 只渲染 `link.dimA() == 当前维度` 的**一侧**，
反向 Link 的 A/B 维度要正确设置，否则 B 侧看不见门。见白板"关键设计决策"第 3 条。

### 3.3 粒子/音效 —— 有，但只在**传送瞬间**【代码】

`PortalTeleportService.playTeleportFeedback`（第 314 行）确实发了：

```java
level.playSound(null, ..., SoundEvents.PORTAL_TRAVEL, ...);
level.sendParticles(ParticleTypes.PORTAL, ...);
```

但它**只在传送真正发生的那一 tick** 调用。玩家"走过门"的过程中、以及站在门前面时，**门本身没有任何粒子**——
这就是"像空气"的感觉来源。IP 的门面会持续渲染扰动粒子。

修复方向：
- **门面持续粒子**：客户端 `PortalRenderHook` 里按门面积撒 `ParticleTypes.PORTAL`（要注意与透视渲染的批次顺序，**不要在 `MultiBufferSource` 批次中间撒**）。
- **靠近提示**：玩家离门 < N 格时加一点音效/粒子，让"这里能过"变得可感知。

⚠️ 性能：粒子是每帧成本，风扇式的门多开几扇会掉帧。参考 `docs/PERFORMANCE.md` 的标记体例，**实测前不要写性能数字**。

---

## 优先级建议

| 排序 | 问题 | 理由 |
|---|---|---|
| **P0** | 问题 2（同维度配不上） | 这是**功能缺口**，不是体验问题；用户明确说"用不了" |
| **P1** | 问题 3.1（tooltip） | 成本最低、收益最直接：现在 5 种手势全靠猜 |
| **P2** | 问题 1（加载动画）方案 A | 观感提升明显，风险低 |
| **P3** | 问题 3.3（持续粒子） | 观感提升，但有性能风险 |
| **P4** | 问题 3.2（返回门） | 改动落在核心数据结构上，风险最高 |

---

## 修改前必读

1. **不要动 `client/PortalRenderHook` 的相机逻辑**（dfd7652 刚改完，斜门 roll 支持是对的，有 8 条测试钉住）。
2. **改动 `client/` 会触发 Client 流水线；改动 `item/`、`net/`、`event/` 现在也会触发**（e768074 补的）。
3. **`PortalFrameBlock#deriveDoor` 不要动**——门框路径一字未改是刻意的，它是自由点路径出问题时的退路。
4. 新增行为要配 JUnit（纯函数）或 GameTest（世界行为）。`GameTestHelper` **没有造 ServerPlayer 的 API**，玩家路径只能靠 `Zombie` 近似 + 人工验收。
5. `docs/MANUAL-ACCEPTANCE.md` 已有 8 个验收项，新增功能请同步补一项并标注"无实测依据"。

---

## 当前未验证项（不要当成已验证）

- **自由点建门整条路径没进过游戏**：三点手感、半格对齐、斜门内画面朝向、左键撤销是否真拦下挖掘。
- 船载门在真实 Sable 环境的端到端表现（验收项 B/C/D/E）。
- 全部性能数字（`docs/PERFORMANCE.md` 里只有代码常量，没有实测）。
- xvfb 像素断言只覆盖**轴对齐门**，斜门的 roll 错误在自动测试里**不会显形**。