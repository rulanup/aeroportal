# 沉浸式传送门（Immersive Portals）建门机制 · 对照报告

> **取证对象**：`iPortalTeam/ImmersivePortalsMod`，分支 `master`，commit `2b1d3546aa60c7d866adfcb7236fba136a8433cb`（2026-04-21）。
> `gradle.properties` 记录 `mod_version=6.0.6`、`minecraft_version=1.21.1` —— 与本项目同一条 MC 版本线，API 语义可直接对照。
> **源码获取**：远程构建机 `guili@192.168.1.8:/tmp/ip-src`（`git clone --depth 1`），本地只读副本在 `%TEMP%\ip-src`，未进入本仓库。
> **本文不含任何实现代码**，代码片段全部是从 IP 源码摘出的原文（仅删去空行/无关行），用于举证。

> **取证时点（重要）**：本报告对「我们」侧的描述以**已提交版本 `e0fdd8e`** 为准。
> 取证时工作区里已存在**他人未提交的进行中重构**（新增 `item/PortalConnectorItem`、`item/PortalConnectorState`、
> `portal/PortalDoorGeometry`、`registry/ModDataComponents`，`PortalFrameBlock` 净删 113 行）——它把原来的私有 `Door` record
> 提成独立类型、把选点状态从「按玩家 UUID 的静态表」迁到「物品数据组件」，但**几何推导本身未变**
> （`deriveDoor` 仍硬编码 `axisH = new Vector3d(0.0, 1.0, 0.0)`，仍以两个 `BlockPos` 为准）。
> 因此本文 §7 的结论对该重构仍然成立，但文中 `PortalFrameBlock.java` 的**行号会随该重构漂移**（例如 `deriveDoor`
> 已从 416 行移到 310 行）。需要精确行号时请用符号名而非行号定位。

## 证据分级标记

| 标记 | 含义 |
|---|---|
| **[源码]** | 本次直接打开该文件、读到该行并原样摘录；行号为该 commit 下的真实行号 |
| **[源码·缺席]** | 通过全仓 grep 确认「不存在该符号/调用点」，作为否定证据 |
| **[推断]** | 由源码事实 + 原版 Minecraft 机制推出，但没有逐行取证；本文会说明推断依据 |

---

## 5 点结论速览（每点一句）

1. **触发方式**：不是「右键方块」，也不是「右键两个点」——是手持 `portal_wand` **在任意空间位置右键 6 次**（每一侧 3 个锚点：左下 → 右下 → 左上），第 6 个点亮起时客户端自动把整份 `ProtoPortal` 用 RPC 发给服务端建门；左键撤销上一个点，潜行+右键切换模式。[源码]
2. **几何确定**：**完全不需要门框**。它拿玩家点出的 3 个自由点直接定一个平面矩形：`宽 = |右下−左下|`、`高 = |左上−左下|`、`法向 = 宽向量 × 高向量`；门面就是这三点张成的矩形，没有「从方块推矩形」这一步。[源码]
3. **任意平面**：**支持**。宽高向量就是两次点击的差值，法向由叉乘给出，代码里没有任何「上方向」参考；服务端只校验宽/高 ∈ (0.001, 64]、两轴近似垂直（点积 ≤ 0.001）、两侧纵横比相同。鼠标落点默认按 1/2 格对齐，然后**投影回平面**，保证不破坏平面性。[源码]
4. **持久化**：门是**实体**（`Portal extends Entity`），字段全写进实体 NBT（`width/height/thickness/axisW/axisH/dimensionTo/destination/portalShape/scale/...`）；没有 SavedData、没有方块实体。key 就是实体 UUID。一道「门」实际是**4 个实体**（正向 / 反向 / 翻转 / 翻转+反向）。[源码]（落盘位置属原版实体存储 [推断]）
5. **坐标系**：`Portal` 的字段是 `width`、`height`、`thickness`、`axisW`、`axisH`（均归一化且互垂）、`dimensionTo`、`destination`、`rotation`（可选四元数）、`scaling`；**「原点」不是独立字段，就是实体自身位置**（`getOriginPos()`）。局部坐标系里平面朝 **+Z**，`(x,y)` 就是门面内的宽/高坐标。[源码]

---

## 1. 建门触发方式

### 1.1 物品与三种模式 [源码]

`src/main/java/qouteall/imm_ptl/peripheral/wand/PortalWandItem.java:93`

```java
public static enum Mode {
    CREATE_PORTAL,
    DRAG_PORTAL,
    COPY_PORTAL;
    
    public static final Mode FALLBACK = CREATE_PORTAL;
```

模式存在物品的 data component 里（`iportal:portal_wand_data`），物品名会带上当前模式：

`PortalWandItem.java:150`
```java
public static final DataComponentType<Mode> COMPONENT_TYPE =
    DataComponentType.<Mode>builder()
        .persistent(MODE_CODEC)
        .build();
```

### 1.2 手势：右键 = 放一个锚点，左键 = 撤销，潜行 = 切模式

`PortalWandItem.java:181`
```java
@Override
public InteractionResultHolder<ItemStack> use(Level world, Player player, InteractionHand hand) {
    ItemStack itemStack = player.getItemInHand(hand);
    Mode mode = itemStack.getOrDefault(COMPONENT_TYPE, Mode.FALLBACK);
    
    if (player.isShiftKeyDown()) {
        if (!world.isClientSide()) {
            if (!PortalWandInteraction.isDragging(((ServerPlayer) player))) {
                Mode nextMode = mode.next();
                itemStack.set(COMPONENT_TYPE, nextMode);
                return new InteractionResultHolder<>(InteractionResult.SUCCESS, itemStack);
            }
        }
    }
    
    if (!player.isShiftKeyDown()) {
        if (world.isClientSide()) {
            onUseClient(mode);
        }
    }
    
    return super.use(world, player, hand);
}
```

要点：
- 走的是 **`Item#use`（右键空气那条路）**，不是 `useOn`。  这个类**没有覆写 `useOn`** [源码·缺席]，所以右键对着方块时也会回落到 `use`（原版 `ItemStack#useOn` 返回 PASS 后继续调用 `use` [推断]，依据是原版交互流程，不是 IP 代码）。
- 潜行+右键 = 切模式；非潜行右键 = 交给客户端处理。
- 左键也被接管：`AttackBlockCallback` 里对拿法杖的玩家返回 `FAIL`，即**法杖不能挖方块**（`PortalWandItem.java:46-52`）[源码]。

`PortalWandItem.java:159`
```java
public static void onClientLeftClick(LocalPlayer player, ItemStack itemStack) {
    if (player.isShiftKeyDown()) {
        showSettings(player);
    }
    else {
        Mode mode = itemStack.getOrDefault(COMPONENT_TYPE, Mode.FALLBACK);
        
        switch (mode) {
            case CREATE_PORTAL -> {
                ClientPortalWandPortalCreation.onLeftClick();
```

`ClientPortalWandPortalCreation.onLeftClick()` 只有一行 `protoPortal.undo()`（`ClientPortalWandPortalCreation.java:67-73`）[源码]。

### 1.3 一次建门 = 6 次右键（每侧 3 点）

`src/main/java/qouteall/imm_ptl/peripheral/wand/ProtoPortal.java:25`

```java
public static enum Stage {
    PlacingFirstSideLeftBottom,
    PlacingFirstSideRightBottom,
    PlacingFirstSideLeftTop,
    PlacingSecondSideLeftBottom,
    PlacingSecondSideRightBottom,
    PlacingSecondSideLeftTop,
    Completed
}
```

放点与完成判定（`src/main/java/qouteall/imm_ptl/peripheral/wand/ClientPortalWandPortalCreation.java:75`）：

```java
public static void onRightClick() {
    Vec3 cursorTarget = cursor.getTarget();
    
    if (cursorTarget == null) {
        return;
    }
    
    ClientLevel world = Minecraft.getInstance().level;
    
    if (world == null) {
        return;
    }
    
    protoPortal.tryPlaceCursor(
        world.dimension(),
        cursorTarget
    );
    
    if (protoPortal.isComplete()) {
        finish();
    }
}
```

`finish()` 只做一件事：把整份 proto 状态 RPC 给服务端（`ClientPortalWandPortalCreation.java:190`）：

```java
public static void finish() {
    LocalPlayer player = Minecraft.getInstance().player;
    if (player == null) {
        return;
    }
    
    McRemoteProcedureCall.tellServerToInvoke(
        "qouteall.imm_ptl.peripheral.wand.PortalWandInteraction.RemoteCallables.finishPortalCreation",
        protoPortal.copy()
    );
    
    reset();
}
```

### 1.4 关键架构差异：**落点在客户端算，服务端只收结果**

`ClientPortalWandPortalCreation.java:122`（`updateDisplay()` 片段实为 `updateDisplay` 内的光标计算）：

```java
Vec3 cursorPointing = null;
int alignment = IPConfig.getConfig().portalWandCursorAlignment;
if (limitingPlane != null) {
    cursorPointing = limitingPlane.value().rayTrace(eyePos, viewVec);
    
    if (cursorPointing != null) {
        // align it and then project onto plane
        // aligning may cause it to be out of the plane
        cursorPointing = WandUtil.alignOnBlocks(player.level(), cursorPointing, alignment);
        cursorPointing = limitingPlane.value().getProjection(cursorPointing);
        
        if (limitingCircle != null) {
            // align it into the circle
            cursorPointing = limitingCircle.value().projectToCircle(cursorPointing);
        }
    }
}
else {
    HitResult hitResult = player.pick(64, RenderStates.getPartialTick(), false);
    
    if (hitResult.getType() == HitResult.Type.BLOCK && (hitResult instanceof BlockHitResult blockHitResult)) {
        // if pointing at a block, use the aligned position on block
        cursorPointing = WandUtil.alignOnBlocks(player.level(), blockHitResult.getLocation(), alignment);
    }
}
```

- 第一个点：直接 `player.pick(64)` 打到方块表面；没打到方块就没有落点（不能凭空点空气）[源码，`hitResult.getType() == BLOCK` 判定]。
- 第二个点起：落点被**约束到第一个点确定的直线上**（`limitingPlane`，是一条「以左下为原点、沿宽方向」的平面约束，见下节），再对齐、再投影回平面。
- 对齐粒度由配置 `portalWandCursorAlignment` 控制，**默认 2（即 1/2 格）**：`IPConfig.java:79` → `public int portalWandCursorAlignment = 2; // zero for no align`。可选 1..64 或 0（完全不对齐）。[源码]

---

## 2. 门的几何怎么确定（是否需要门框）

### 2.1 结论：wand 路径**不需要任何门框方块**

服务端收到 proto 后不做任何「扫方块」动作，直接用 6 个坐标建实体：

`src/main/java/qouteall/imm_ptl/peripheral/wand/PortalWandInteraction.java:239`

```java
Portal portal = Portal.ENTITY_TYPE.create(McHelper.getServerWorld(firstSideDimension));
Validate.notNull(portal);
portal.setOriginPos(
    firstSideLeftBottom
        .add(firstSideHorizontalAxis.scale(0.5))
        .add(firstSideVerticalAxis.scale(0.5))
);
portal.setWidth(firstSideWidth);
portal.setHeight(firstSideHeight);
portal.setAxisW(firstSideHorizontalUnitAxis);
portal.setAxisH(firstSideVerticalUnitAxis);

portal.setDestDim(secondSideDimension);
portal.setDestination(
    secondSideLeftBottom
        .add(secondSideHorizontalAxis.scale(0.5))
        .add(secondSideVerticalAxis.scale(0.5))
);

portal.setScaling(secondSideWidth / firstSideWidth);

DQuaternion secondSideOrientation = DQuaternion.matrixToQuaternion(
    secondSideHorizontalUnitAxis,
    secondSideVerticalUnitAxis,
    secondSideHorizontalUnitAxis.cross(secondSideVerticalUnitAxis)
);
portal.setOtherSideOrientation(secondSideOrientation);
```

即：**原点 = 三点矩形的中心**（左下 + 半宽 + 半高），宽高 = 两个向量的长度。

### 2.2 三个点如何张成矩形

`src/main/java/qouteall/imm_ptl/peripheral/wand/ProtoPortalSide.java:44`

```java
public Vec3 getHorizontalAxis() {
    assert rightBottom != null;
    return rightBottom.subtract(leftBottom);
}

public Vec3 getVerticalAxis() {
    assert leftTop != null;
    return leftTop.subtract(leftBottom);
}

public Vec3 getNormal() {
    return getHorizontalAxis().cross(getVerticalAxis()).normalize();
}

public double getWidth() {
    return getHorizontalAxis().length();
}

public double getHeight() {
    return getVerticalAxis().length();
}
```

点是怎么放进去的（`ProtoPortalSide.java:153`）——顺序固定，**第三点即高向量**，没有别的自由度：

```java
public void placeCursor(Vec3 pos) {
    if (rightBottom == null) {
        rightBottom = pos;
    }
    else if (leftTop == null) {
        leftTop = pos;
    }
    else {
        throw new IllegalStateException();
    }
}
```

### 2.3 约束：第二、第三点被压到「过左下、沿宽方向」的一条线上

注意 `getCursorConstraintPlane()` 构造的是 `new Plane(leftBottom, getHorizontalAxis())`（`ProtoPortalSide.java:94-103`）[源码]，即**平面以宽向量为法向、过左下点**——玩家第二个点只能落在「与第一个点同一水平线」的那条**平面带**上（而不是一个点）。这样第二次点击只能决定**宽**（沿该平面带滑动），第三点再由圆约束决定高：

`ProtoPortalSide.java:105`
```java
public WithDim<Circle> getCursorConstraintCircle(double heightDivWidth) {
    if (isComplete()) { return null; }
    if (rightBottom == null) { return null; }
    
    WithDim<Plane> plane = getCursorConstraintPlane();
    Validate.notNull(plane);
    
    Vec3 horizontalAxis = getHorizontalAxis();
    double width = horizontalAxis.length();
    
    double constraintHeight = width * heightDivWidth;
    
    return new WithDim<>(dimension, new Circle(plane.value(), leftBottom, constraintHeight));
}
```

这条圆的半径是 `width * 第一侧的 height/width` —— **第二侧必须与第一侧同纵横比**，这就是 `scaling` 只存一个标量的原因。

### 2.4 服务端校验（建门前的硬门槛）

`PortalWandInteraction.java:148`
```java
if (Math.abs(firstSideWidth) < 0.001 || Math.abs(firstSideHeight) < 0.001) { ... }
if (firstSideHorizontalUnitAxis.dot(firstSideVerticalUnitAxis) > 0.001) { ... }
if (firstSideWidth > SIZE_LIMIT || firstSideHeight > SIZE_LIMIT) { ... }   // SIZE_LIMIT = 64
```

`PortalWandInteraction.java:191`
```java
if (Math.abs((firstSideHeight / firstSideWidth) - (secondSideHeight / secondSideWidth)) > 0.001) {
    player.sendSystemMessage(Component.literal("The two sides have different aspect ratio"));
```

另外还有一条「同维度时两扇门不许重叠」的几何检测（`PortalWandInteraction.java:197-237`：法向点积 > 0.99 判共面、再判平面距离 < 0.001、再判矩形区间相交）[源码]——重叠时**只建一扇**（`PortalWandInteraction.java:273-280`）。

### 2.5 反例：IP 里**确实存在**一条需要门框的路径，但那是原版下界门

`src/main/java/qouteall/imm_ptl/core/portal/nether_portal/BlockPortalShape.java:331`
```java
return frameAreaWithoutCorner.stream().map(mapper).allMatch(isObsidian);
```

这条路径把黑曜石门框读成 `BlockPortalShape`（`anchor/area/innerAreaBox/totalAreaBox/axis/frameAreaWithCorner` 等字段，`BlockPortalShape.java:32-45`）[源码]，然后在空腔里**填方块**：

`src/main/java/qouteall/imm_ptl/core/portal/nether_portal/NetherPortalGeneration.java:97`
```java
public static void setPortalContentBlock(
    ServerLevel world,
    BlockPos pos,
    Direction.Axis normalAxis
) {
    world.setBlockAndUpdate(
        pos,
        PortalPlaceholderBlock.instance.defaultBlockState().setValue(
            PortalPlaceholderBlock.AXIS, normalAxis
        )
    );
}
```

`PortalPlaceholderBlock` 本体是**无碰撞、不可见、发光 15** 的占位方块（`src/main/java/qouteall/imm_ptl/core/portal/PortalPlaceholderBlock.java:53`）：

```java
public static final PortalPlaceholderBlock instance = new PortalPlaceholderBlock(
    FabricBlockSettings.create()
        .noCollission()
        .sound(SoundType.GLASS)
        .strength(1.0f, 0)
        .noOcclusion()
        .noLootTable()
        .lightLevel((s) -> 15)
);
```

**全仓只有 `NetherPortalGeneration` 写入这个方块** [源码·缺席]（`grep -rn PortalPlaceholderBlock src/main` 的写入点只有该文件:104）。所以：

- **wand 建的门 = 纯实体，世界里一个方块都没有**；
- 只有「把原版下界门接成跨维度门」那条路才需要门框 + 占位方块。

> 顺带说明你提到的两个类：`PortalManhattanProjection` 与 `PortalConnector` 在**当前 master 中不存在**（`grep -rn 'ManhattanProjection' src/` 零命中）[源码·缺席]。历史上的 `PortalManhattanProjection` 应已被现在的 `PortalShape` 体系取代，但**具体被哪个类等价替换我没有取证**，属未知；`NetherPortalMatcher`（`core/portal/nether_portal/`）只服务于「找一块空地放下界门」这条原版路径，不参与 wand 建门。

---

## 3. 能不能斜着放：任意平面支持到什么程度

### 3.1 结论：**任意平面，无 up 参考**

`ProtoPortalSide` 里只有 `leftBottom / rightBottom / leftTop` 三个自由坐标，没有 `Direction`、没有「上」常量、没有「必须竖直」的判定 [源码]。法向完全由两个向量叉乘得到：

`ProtoPortalSide.java:54`
```java
public Vec3 getNormal() {
    return getHorizontalAxis().cross(getVerticalAxis()).normalize();
}
```

### 3.2 宽高向量怎么来的（这就是「构造门面坐标的数学」）

| 量 | 来源 | 代码位置 |
|---|---|---|
| 宽向量 `W` | `rightBottom − leftBottom` | `ProtoPortalSide.getHorizontalAxis()` |
| 高向量 `H` | `leftTop − leftBottom` | `ProtoPortalSide.getVerticalAxis()` |
| 法向 `N` | `W × H`（归一化） | `ProtoPortalSide.getNormal()` |
| 宽 `w` | `\|W\|` | `getWidth()` |
| 高 `h` | `\|H\|` | `getHeight()` |
| 原点 | `leftBottom + W/2 + H/2`（矩形中心） | `PortalWandInteraction.java:241-245` |
| 朝向（本侧） | `DQuaternion.fromFacingVecs(Ŵ, Ĥ)` | `ProtoPortalSide.toUnilateralPortalState()` |
| 朝向（对侧） | `DQuaternion.matrixToQuaternion(Ŵ', Ĥ', Ŵ'×Ĥ')` | `PortalWandInteraction.java:260-265` |
| 缩放 | `w'/w`（单标量，故要求同纵横比） | `PortalWandInteraction.java:258` |

本侧转状态的那段（`ProtoPortalSide.java:165`）：

```java
public UnilateralPortalState toUnilateralPortalState() {
    Validate.isTrue(isComplete());
    
    Vec3 horizontalAxis = getHorizontalAxis();
    Vec3 verticalAxis = getVerticalAxis();
    
    return new UnilateralPortalState(
        dimension,
        leftBottom.add(horizontalAxis.scale(0.5)).add(verticalAxis.scale(0.5)),
        DQuaternion.fromFacingVecs(
            horizontalAxis.normalize(),
            verticalAxis.normalize()
        ),
        horizontalAxis.length(),
        verticalAxis.length()
    );
}
```

### 3.3 任意平面的「可用性支撑」：对齐后必须回投影

因为 1/2 格对齐会把点挪离原平面，IP 在对齐后**强制投影回平面**（`ClientPortalWandPortalCreation.java:131-132`，见 1.4 的摘录）[源码]。这保证了「三点仍然共面、两轴仍然严格垂直」——否则服务端的点积校验会挂。

### 3.4 本侧与对侧是**独立两个平面**，不是同一平面

`firstSide` 与 `secondSide` 各有自己的三个点、自己的法向、自己的朝向四元数（`ProtoPortal / ProtoPortalSide` 结构 + `setOtherSideOrientation`）[源码]。也就是说：**两端可以朝向完全不同**，不只是「同一平面翻转」。

---

## 4. 门的持久化

### 4.1 门 = 实体，走实体 NBT

`src/main/java/qouteall/imm_ptl/core/portal/Portal.java:83`
```java
public class Portal extends Entity implements
    PortalLike, IPEntityEventListenableEntity {
    private static final Logger LOGGER = LogUtils.getLogger();
    
    public static final EntityType<Portal> ENTITY_TYPE = createPortalEntityType(Portal::new);
```

`Portal.java:232`
```java
@Override
protected void readAdditionalSaveData(CompoundTag compoundTag) {
    width = compoundTag.getDouble("width");
    height = compoundTag.getDouble("height");
    thickness = compoundTag.getDouble("thickness");
    axisW = Helper.getVec3d(compoundTag, "axisW").normalize();
    axisH = Helper.getVec3d(compoundTag, "axisH").normalize();
    dimensionTo = Helper.getWorldId(compoundTag, "dimensionTo");
    destination = Helper.getVec3d(compoundTag, "destination");
    specificPlayerId = Helper.getUuid(compoundTag, "specificPlayer");
    
    if (compoundTag.contains("portalShape")) {
        CompoundTag portalShapeTag = compoundTag.getCompound("portalShape");
        PortalShape portalShape = PortalShapeSerialization.deserialize(portalShapeTag);
```

`Portal.java:365`
```java
@Override
protected void addAdditionalSaveData(CompoundTag compoundTag) {
    compoundTag.putDouble("width", width);
    compoundTag.putDouble("height", height);
    compoundTag.putDouble("thickness", thickness);
    Helper.putVec3d(compoundTag, "axisW", axisW);
    Helper.putVec3d(compoundTag, "axisH", axisH);
    Helper.putWorldId(compoundTag, "dimensionTo", dimensionTo);
    Helper.putVec3d(compoundTag, "destination", getDestPos());
    ...
    CompoundTag portalShapeTag = PortalShapeSerialization.serialize(getPortalShape());
    compoundTag.put("portalShape", portalShapeTag);
```

- **存哪**：实体 NBT → 由原版实体存储落盘（region 文件的 entities 段）。IP 自己**没有**任何 SavedData / 方块实体来存门 [源码·缺席：`Portal` 全部字段都在上面的 NBT 方法里]。具体落在哪个文件属原版机制 [推断]。
- **key 是什么**：实体 UUID（`WandUtil.getPortalByUUID` → `McHelper.getEntityByUUID`，`WandUtil.java:47`）[源码]。
- **运行期索引**：没有全局表；靠「当前维度 + 实体列表」查。所以跨维度门的另一半不在本维度实体表里，只能靠 `dimensionTo + destination` 现算。

### 4.2 一道门 = 4 个实体

`PortalWandInteraction.java:267`
```java
Portal flippedPortal = PortalManipulation.createFlippedPortal(portal, Portal.ENTITY_TYPE);
Portal reversePortal = PortalManipulation.createReversePortal(portal, Portal.ENTITY_TYPE);
Portal parallelPortal = PortalManipulation.createFlippedPortal(reversePortal, Portal.ENTITY_TYPE);

McHelper.spawnServerEntity(portal);

if (overlaps) {
    player.sendSystemMessage(Component.translatable("imm_ptl.wand.overlap"));
}
else {
    McHelper.spawnServerEntity(flippedPortal);
    McHelper.spawnServerEntity(reversePortal);
    McHelper.spawnServerEntity(parallelPortal);
}
```

「翻转」只是把 `axisW` 取反、位置/朝向照抄（`PortalManipulation.java:132` 起）[源码]：

```java
public static <T extends Portal> T createFlippedPortal(Portal portal, EntityType<T> entityType) {
    Level world = portal.level();
    T newPortal = entityType.create(world);
    ...
    newPortal.setWidth(portal.getWidth());
    newPortal.setHeight(portal.getHeight());
    newPortal.setThickness(portal.getThickness());
    newPortal.setAxisW(portal.getAxisW().scale(-1));
    newPortal.setAxisH(portal.getAxisH());
    newPortal.setPortalShape(portal.getPortalShape().getFlipped());
```

所以 IP 的「双向可穿」是靠**四个实体的朝向组合**实现的，不是靠一份双向数据。

---

## 5. 它的坐标系

### 5.1 `Portal` 的字段定义

`Portal.java:113`
```java
protected double width = 0;
protected double height = 0;
protected double thickness = 0;

protected Vec3 axisW;
protected Vec3 axisH;

protected ResourceKey<Level> dimensionTo;

protected Vec3 destination;

protected boolean teleportable = true;

protected @Nullable PortalShape portalShape;

protected double scaling = 1.0;
```

取值语义在 getter 的注释里写得很直接（`Portal.java:1414-1449`）[源码]：

```java
/**
 * The portal area length along axisW
 */
public double getWidth() {
    return width;
}
...
/**
 * axisW and axisH define the orientation of the portal
 * They should be normalized and should be perpendicular to each other
 */
public Vec3 getAxisW() {
    return axisW;
}
```

- **原点**：不是字段，= 实体自身位置 `getOriginPos()`（`Portal.java:1274` 处 `Vec3 originPos = getOriginPos();`）[源码]。
- **轴**：`axisW` / `axisH` 均已归一化且互垂；**注意它们不是「宽/高的终点」，而是单位方向**，长度由 `width/height` 单独存。
- **另一侧**：`dimensionTo`（维度）+ `destination`（对面矩形中心）+ `otherSideOrientation`（四元数）+ `scaling`（单标量）。

### 5.2 局部坐标约定：平面朝 +Z

`src/main/java/qouteall/imm_ptl/core/portal/animation/UnilateralPortalState.java:28`
```java
public record UnilateralPortalState(
    ResourceKey<Level> dimension,
    Vec3 position,
    
    // the orientation rotation rotates portal from "local orientation" to world orientation
    // in the local orientation, the flat portal is facing positive Z
    DQuaternion orientation,
    
    double width,
    double height,
    double thickness,
```

即**局部系里门面是 z=0 平面、正面朝 +Z**，`(x,y)` 是门面内坐标，`x ∈ [-w/2, w/2]`、`y ∈ [-h/2, h/2]`（矩形命中的判定就是这样写的，`RectangularPortalShape.raytracePortalShapeByLocalPos`：`Math.abs(hit.x()) < width / 2 + leniency && Math.abs(hit.y()) < height / 2 + leniency`，`shape/RectangularPortalShape.java:99-104`）[源码]。

### 5.3 一个把语义讲全的公式

`Portal.java:1403`
```java
public Matrix4d getFullSpaceTransformation() {
    Vec3 originPos = getOriginPos();
    Vec3 destPos = getDestPos();
    DQuaternion rot = getRotationD();
    return new Matrix4d()
        .translation(destPos.x, destPos.y, destPos.z)
        .scale(getScale())
        .rotate(rot.toMcQuaternion())
        .translate(-originPos.x, -originPos.y, -originPos.z);
}
```

`p' = destPos + scale · R · (p − originPos)` —— 位置、朝向、缩放三件事各自的来源一目了然。

### 5.4 局部 (u,v) 的取法

`src/main/java/qouteall/imm_ptl/core/portal/util/PortalLocalXY.java:19`
```java
public static PortalLocalXY fromOffset(Portal portal, Vec3 offset) {
    return new PortalLocalXY(
        portal.getAxisW().dot(offset), portal.getAxisH().dot(offset)
    );
}
```

---

## 6. 对照表：沉浸式传送门 vs Aero Portals

| 维度 | 沉浸式传送门（IP） | Aero Portals（我们） | 差异性质 |
|---|---|---|---|
| **建门方式** | 手持 `portal_wand`，**右键 6 次放 6 个自由空间锚点**（每侧：左下→右下→左上），第 6 点自动建门；左键撤销；潜行+右键切模式（建/拖/复制） | 手持 `portal_connector` **右键 `portal_frame` 方块**：同一维度点两个对角 → 该维度成门；换到另一维度再点两个对角 → 潜行右键确认配对 | 手感差一个时代：IP 是「自由空间三点」，我们是「方块格点两点 + 跨维度配对」 |
| **是否需要门框方块** | **不需要**（wand 路径零方块，纯实体）。仅「接入原版下界门」那条路要黑曜石框 | **需要**，但它的作用只是①交互面（`useItemOn` 挂在 `PortalFrameBlock` 上）②把内腔围出可走通道；**几何不用它**——`deriveDoor` 只读两个被点方块的 `BlockPos`，从不扫环 | 我们的「门框」是交互与玩法需求，不是几何需求 |
| **支持任意平面** | **是**。三点定面、`N = W × H`、无 up 参考；两端朝向各自独立（各一个四元数） | **否**。`axisH` 硬编码 `(0,1,0)`；`dx>0 && dz>0` 直接拒绝（`PortalFrameBlock.java:423`）；命令也强制水平朝向（`AeroPortalsCommand.java:216-222`） | 这是**唯一**功能级差距，且数据层并不挡（见 §7） |
| **状态存储** | `Portal` **实体** + 实体 NBT；无 SavedData、无方块实体；一扇门 = **4 个实体** | `PortalSavedData`（overworld `DataStorage`，名 `aeroportal_links`）+ 内存 `UUID → PortalLink`；一扇门 = **1 条 `PortalLink`** | 我们更省：一份数据表达双向；代价是没有原生实体可供其它 mod 交互 |
| **端点的坐标表示** | 世界坐标 + 四元数 + 单标量缩放 | `PortalEndpoint`（`FrameSpace`【World / SubLevel】+ `localOrigin` + `axisW/axisH` + `width/height`） | 我们有**参考系**概念（船载门必需），IP 没有——它的门是绝对世界实体 |
| **两侧尺寸不一致** | 用 `scaling` 缩放实体，**强制两侧同纵横比** | 只做刚体映射、不缩放；允许不同尺寸但会提示（`PortalFrameBlock.java:398-406`） | 取舍不同：IP 保证「过门后视觉一致」，我们保证「过门后尺度不变」 |
| **交互在哪一侧计算** | 客户端：射线求交 + 网格对齐 + 投影 + 预览，最后一次 RPC | 服务端：全部判定在 `useItemOn` 里，客户端只做摆手反馈 | 我们要做自由空间选点，就必须补客户端这一层 |
| **形状能力** | `PortalShape` 接口：矩形 / 特殊平面 / 多边形 mesh（`PortalShape.java` 200 行接口） | 只有矩形（`PortalGeometry` 的 `width/height` + `containsLocal`） | 目前不需要，但接口位是空的 |

---

## 7. 我们的改动可行性评估：「不需要门框 + 任意平面」

### 7.1 总判断

**数据层与数学层已经是通用的，不用改；阻塞全在「生产端」（几何从哪来）与「消费端」（相机能不能表达 roll）。**

判断依据（全部 [源码]，是本仓库现有实现）：

- `PortalGeometry` 只要求 `axisW/axisH` 归一化 + 互垂、`width/height > 0`——**没有任何「axisH 必须是世界 up」的校验**（`portal/PortalGeometry.java:13-36`）。
- `PortalEndpoint` 只存 `space + localOrigin + axisW + axisH + width/height`，序列化逐分量写盘（`portal/PortalEndpoint.java:11-66`）——任意基底都能存。
- `PortalTransform` 的旋转按列构造 `S = [W H N]`、`D = [−W' H' −N']`、`R = D·Sᵀ`（`portal/PortalTransform.java:31-39`）——对任意正交基成立。
- `PortalCrossingDetector` / `PortalTeleportService` 全部通过 `toLocal/fromLocal` 表达局部坐标，没有世界轴假设。
- `PortalSurfaceRenderer` / `ObliqueProjection` / `PortalScreenBounds` 都按 `origin + u·axisW + v·axisH` 与「任意平面斜裁剪」写成。

### 7.2 需要改的类（按优先级）

| # | 类 / 位置 | 现状 | 要改成什么样（只描述，不写实现） |
|---|---|---|---|
| 1 | `block/PortalFrameBlock.java:416-503` `deriveDoor` | `axisH = (0,1,0)`；`dx>0 && dz>0` 直接拒绝；几何由两个方块格点 + 内缩推出；`Door` record 同时持有维度/角点/几何 | 改成「三点自由输入 → 几何」。`Door` 里的 `a/b`（`BlockPos`）必须换成自由坐标类型，否则类型系统会持续把几何拉回格点 |
| 2 | 建门入口：`PortalFrameBlock.useItemOn` | 交互面是方块本身 → 「不需要门框」就必然失去触发面 | 搬到物品的 `use()`（右键空气），或保留方块交互作为「兼容模式」；两条入口共用同一个几何构造器 |
| 3 | 新增客户端选点/预览 + C2S 包 | 完全没有；`AeroPortalsNetwork` 目前只有 3 个 S2C + 1 个 C2S（`playToServer(PortalViewSubscribePayload)`，`AeroPortalsNetwork.java:47-52`） | 需要：客户端射线求交、锚点预览线框、以及一个 `playToServer` 的「提交三点」包。**网络层机制已存在，不用新建通道** |
| 4 | `client/PortalRenderHook.java:297-326` | 用 `ItemEntity` 幽灵设 `setYRot/setXRot`，再 `camera.setup(...)` → 只表达 **yaw/pitch** | 任意平面一旦相对世界「歪」（相对 roll 分量非零），门内画面会歪/裁错（见 §8） |
| 5 | `teleport/PortalTeleportService.java:255-267` | 过门后朝向由 `newLook` 反解 yaw/pitch，并 `setYRot/setXRot` | 同样丢 roll。**这是原版实体朝向的固有约束**（实体只有 yaw/pitch，没有 roll），改不了，只能接受「过门后视角回正」 |

### 7.3 现有设计里会挡路的具体耦合点

**(a) `PortalFrameBlock` → `PortalEndpoint` 的耦合是「值传递」，不是「类型耦合」**

`Door.endpoint(ServerLevel)` 只是把已经算好的 `origin/axisW/axisH/width/height` 交给 `PortalEndpoint.world(...)` 或 `onSubLevel(...)`（`PortalFrameBlock.java:156-169`）。所以**改几何来源不需要动 `PortalEndpoint`** —— 这是好消息。真正的耦合在 `Door` 自己：

```java
private record Door(ResourceKey<Level> dimension, BlockPos a, BlockPos b,
                    Vector3d origin, Vector3d axisW, Vector3d axisH, Vector3d normal,
                    double width, double height) {
```

`BlockPos a, b` 既用于日志（`nearSide.a().toShortString()`），又隐含「几何可复算」的语义。自由三点后这两字段必须换类型，牵动 `buildLink` 的日志、提示文案与所有测试构造点。**该点在工作区已有一份进行中的响应**（未提交：`Door` → `portal/PortalDoorGeometry` 独立 record、选点状态 → 物品数据组件），但它仍保留 `BlockPos a, b` 与 `deriveDoor` 的竖直推导，所以「任意平面」并未因此解决。

**(b) 「内腔 vs 外沿」的语义会被门框消失一起带走**

`deriveDoor` 现在算的是 **内腔**（`width = outerWidth - 2`），理由写在注释里：门框是实心方块，门面若覆盖门框，实体永远走不过去（`PortalFrameBlock.java:431-435`）。没有门框之后，这个 −2 的偏移不再有意义，最小尺寸下限（`MIN_HEIGHT = 2`）也要重新定义。

**(c) 三处「竖直性」硬编码（grep 全量，就这三处 + 一个演示）**

| 位置 | 内容 |
|---|---|
| `block/PortalFrameBlock.java:467` | `Vector3d axisH = new Vector3d(0.0, 1.0, 0.0);` |
| `block/PortalFrameBlock.java:423-425` | `if (dx > 0 && dz > 0) { ...not_coplanar... }` |
| `command/AeroPortalsCommand.java:366-367` | `axisH = (0,1,0); axisW = axisH.cross(normal).normalize();`，且 `isUsableFacing` 只允许水平朝向（`AeroPortalsCommand.java:216-222`，注释直言「朝上下时 axisW 退化成零向量」） |
| `AeroPortals.java:74-76` | 冒烟演示同样写死 `(0,1,0)`（非交互路径，可最后处理） |

注意第 3 处的注释恰好点出**正确的通用做法**：`axisW = up × normal` 在上方向与法向共线时退化。任意平面的解法不是「换一个 up」，而是**根本不引入 up**——直接由两轴叉乘得第三轴（IP 就是这么做的，见 §3.2）。

**(d) 渲染侧的 roll（真正的硬点，见 §8）**

**(e) 次要但会漏的：跨维度地形管线的「世界 Y 高度场」**

`AeroPortalsNetwork.handleSubscribe` 把对侧地形采样成 `heights[16x16]`（世界 Y），客户端 `RemoteTerrainMath.columnGeometry` 用 `baseY + height + 1.0` 构造顶面、沿世界 `−Y` 拉裙边（`client/RemoteTerrainMath.java:44-62`）。任意平面下这套仍能画（它把点过变换映射到 A 侧，是通用的），只是「裙边」不再垂直于门面法向，斜面上观感会怪 [推断，未实测]。

**(f) 测试面**

现有 `@Test` / GameTest 里大量用 `AXIS_H = (0,1,0)` 构造门（`gametest/PortalTeleportGameTest.java:36`、`VelocitySemanticsGameTest.java:46`、`LivingEntityTeleportGameTest.java:42`）。这些**不会挡路**，但新增能力必须补「非轴对齐 + 带 roll」的用例——`PITFALLS` 里已经记过一例（JOML 9 参构造列主序导致非轴对齐门整体差 180°），同类错误只会在非轴对齐下暴露。

### 7.4 我建议的改动边界（不含实现）

- **不要动**：`PortalGeometry`、`PortalEndpoint`、`PortalSavedData`、`PortalLink`、`PortalTransform`、`PortalCrossingDetector`。它们已经是通用的，改动只会引入回归面。
- **必须加**：一个「三点 → `(origin, axisW, axisH, width, height)`」的纯函数构造器（可单测，类似 IP 的 `ProtoPortalSide`），把 `PortalFrameBlock` 里那份逻辑抽出去；`PortalFrameBlock` 与命令都改成调用它。
- **可后置**：客户端预览、任意平面的渲染 roll（先能建、能传，再谈画面）。

---

## 8. 我认为最难改的一处

**客户端虚拟相机的 roll —— `client/PortalRenderHook.java:297-326`。**

不是「建门入口从方块搬到物品」（那是工作量，不是难度：机制清楚、边界清楚、可拆可测），也不是几何构造函数化（纯数学、可单测）。真正难的是这一处，理由三条：

1. **它丢的量是「必须有人表达」的量。** 现在虚拟相机的姿态是完整四元数：

```java
// client/PortalCameraMath.java:20
public static Pose virtualCamera(PortalGeometry src, PortalGeometry dst, Pose camera) {
    if (src.signedDistance(camera.position()) <= 0.0) {
        return null;
    }
    Vector3d position = PortalTransform.mapPosition(src, dst, camera.position());
    Quaterniond rotation = PortalTransform.rotationBetween(src, dst)
        .mul(new Quaterniond(camera.rotation()), new Quaterniond());
    return new Pose(position, rotation);
}
```

   但紧接着在 `PortalRenderHook` 里被**压成两个欧拉角**：

```java
// client/PortalRenderHook.java:309
Vector3d forward = virtual.rotate(new Vector3d(0, 0, -1));
float yaw = (float) Math.toDegrees(Math.atan2(-forward.x, forward.z));
float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, forward.y))));

ItemEntity ghost = new ItemEntity(...);
ghost.setYRot(yaw);
ghost.setXRot(pitch);
...
camera.setup(minecraft.level, ghost, true, false, partialTick);
```

   一旦门对相对世界带 roll（任意平面必然会出现：两面法向各自独立、两侧基底之间是一个任意旋转），`forward` 只能定「看哪儿」，**定不了「歪多少」**。画面会转不正、斜裁剪面也会跟着错位。

2. **它不能靠「直接塞矩阵」简单绕过，因为相机对象是共享的。** 代码里确实已经自己拼了 view 矩阵（`PortalRenderHook.java:331-332`）并传给 `renderLevel` 与 `prepareCullFrustum`，看起来「绕开 camera 就行」；但 `camera` 这个对象同时被雾、天空、实体朝向、遮挡/排序等多处读取。只改矩阵不改相机 → 出现「门里地形歪着、门里实体却正着」这类**只在特定角度出现**的错位，最难定位的那种 bug。要么彻底不用 `Camera`（改用纯矩阵路径并接受伴随子系统的不一致），要么给 `Camera` 注入 roll——那要碰原版 `Camera#setup` 的语义（它从玩家实体的 yaw/pitch 反推，没有 roll 通道）。

3. **验证成本最高。** 我们现有的客户端证据是 xvfb 下的像素断言（inside=577 / outside=0），但那一套只覆盖**轴对齐门**：门面正对相机时 roll 恒为 0，错误完全不显形。要抓住它，必须先造出「门面倾斜且相对世界带 roll」的场景，再想一个能区分「歪了」与「没歪」的像素判据——这比写代码本身更花时间。

一句话：**数据层已经把「任意平面」准备好了，能建、能存、能传；卡住「看起来也对」的是渲染端的相机自由度。** 这也解释了 IP 为什么在渲染上花了那么大力气（`TransformationManager` 里逐层叠加相机旋转、`PortalRenderer` 里用 `portal.getRotation()` 四元数整块 `mulPose`，`src/main/java/qouteall/imm_ptl/core/render/TransformationManager.java:24-28,138-156`、`render/renderer/PortalRenderer.java:274-278`）[源码]——它从一开始就不把相机姿态压成欧拉角。

---

## 9. 证据索引（本文引用的全部文件:行）

### Immersive Portals（commit 2b1d3546）

| 文件 | 关键行 | 用途 |
|---|---|---|
| `peripheral/wand/PortalWandItem.java` | 39-57, 93-96, 150-153, 159-179, 181-203 | 物品、模式、手势、禁挖方块 |
| `peripheral/wand/ProtoPortal.java` | 25-33, 118-149 | 6 点状态机、放点 |
| `peripheral/wand/ProtoPortalSide.java` | 44-75, 95-124, 153-163, 165-181 | 宽/高/法向、约束平面与圆、转状态 |
| `peripheral/wand/ClientPortalWandPortalCreation.java` | 67-96, 122-147, 190-202 | 落点计算、对齐+投影、RPC 建门 |
| `peripheral/wand/WandUtil.java` | 62-90 | `alignOnBlocks` 网格对齐 |
| `peripheral/wand/PortalWandInteraction.java` | 120-200, 239-285 | 服务端校验与实体装配、4 门簇 |
| `core/portal/Portal.java` | 83-141, 232-253, 365-381, 1403-1449 | 实体、字段、NBT、变换公式 |
| `core/portal/PortalPlaceholderBlock.java` | 26-61, 156-159 | 占位方块定义 |
| `core/portal/nether_portal/NetherPortalGeneration.java` | 96-110 | 唯一写入占位方块处 |
| `core/portal/nether_portal/BlockPortalShape.java` | 32-45, 331, 349 | 门框（黑曜石）识别 |
| `core/portal/PortalManipulation.java` | 132-160 | `createFlippedPortal` |
| `core/portal/shape/RectangularPortalShape.java` | 82-109, 141-158 | 局部矩形命中与视口网格 |
| `core/portal/util/PortalLocalXY.java` | 19-32 | `(u,v)` 取法 |
| `core/portal/animation/UnilateralPortalState.java` | 27-40 | 局部系「朝 +Z」约定 |
| `core/render/TransformationManager.java` | 24-28, 138-156 | 相机旋转的逐层叠加 |
| `core/platform_specific/IPConfig.java` | 79 | `portalWandCursorAlignment = 2` |

### 本仓库（Aero Portals）

| 文件 | 关键行 | 用途 |
|---|---|---|
| `block/PortalFrameBlock.java` | 416-503 | `deriveDoor`：竖直假设、格点量化、内腔 −2 |
| `block/PortalFrameBlock.java` | 156-169, 398-406 | `Door → PortalEndpoint`、尺寸不一致提示 |
| `portal/PortalGeometry.java` | 13-41, 68-72 | 任意正交基底的不变量 |
| `portal/PortalEndpoint.java` | 11-33, 35-66 | 参考系 + 任意基底 + NBT |
| `portal/PortalTransform.java` | 18-39, 108-114 | 刚体旋转 `R = D·Sᵀ` |
| `data/PortalSavedData.java` | 15-19, 48-56 | 存档表 |
| `command/AeroPortalsCommand.java` | 216-222, 364-374 | 命令的竖直约束 |
| `client/PortalCameraMath.java` | 20-28 | 虚拟相机四元数 |
| `client/PortalRenderHook.java` | 297-332 | 四元数 → yaw/pitch（roll 丢失点） |
| `client/RemoteTerrainMath.java` | 44-62 | 世界 Y 高度场 + 竖直裙边 |
| `AeroPortalsNetwork.java` | 35-52 | 现有 3 S2C + 1 C2S 通道 |

---

## 10. 尚未取证 / 存疑

1. **`PortalManhattanProjection` 的下落**：当前 master 全仓无此符号 [源码·缺席]；它历史上的作用与现在的替代者**未取证**，不要据此推断「IP 现在不做曼哈顿投影」——只能说这个版本没有这个类。
2. **IP 的客户端相机到底能不能呈现 roll**：它把朝向存成四元数并用 `mulPose` 整块应用 [源码]，但「完整四元数 → 最终屏幕画面」我没逐行跟到相机侧；本文对「IP 能正确呈现倾斜门」这一点的表述属 [推断]。
3. **IP 门实体的落盘位置**：`Portal` 覆写的是实体 NBT 方法 [源码]，具体写进哪个 region 文件属原版实体存储 [推断]。
4. **`PortalWandItem` 未覆写 `useOn` → 右键方块会回落到 `use`**：这是原版 `ItemStack#useOn` 流程 [推断]，IP 源码只提供了「没有覆写」这个事实 [源码·缺席]。
5. **任意平面下我们跨维度地形的观感**：「仍能画、只是裙边不对齐法向」属 [推断]，没有斜面上实测。

---

*本报告只做调研，未修改任何代码。IP 源码仅存在于远程 `/tmp/ip-src` 与本地 `%TEMP%\ip-src`，未复制进本仓库。*
