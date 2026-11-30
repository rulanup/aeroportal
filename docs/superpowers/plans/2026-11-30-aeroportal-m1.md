# Aero Portals M1 实现计划（基础模型 + 静态门传送）

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 交付一个可编译、可测试、能实际传送实体的传送门核心：门的数据模型、纯数学变换、跨越检测、服务端传送服务与调试命令。

**架构：** 全部几何/速度/朝向运算放在无 Minecraft 依赖的纯数学层（JOML），由 JUnit 覆盖；Minecraft 侧只做「取姿态 → 调数学 → 写回实体」的薄胶水，由 GameTest 覆盖。这样渲染与跨维度（M3/M4）可以在此之上增量开发，不回头改数学层。

**技术栈：** Java 21、NeoForge 21.1.249、ModDevGradle 2.0.144、Gradle 9.2.1、JOML、JUnit 5、NeoForge GameTest。

**规格：** `docs/superpowers/specs/2026-11-30-aeroportal-design.md`

> 本计划只覆盖规格中的 **M1**。M2（船载绑定）、M3（同维度透视）、M4（跨维度）、M5（收尾）各自另立计划，M1 完成后编写。

## 全局约束

- Minecraft 1.21.1，NeoForge `21.1.249`，ModDevGradle `2.0.144`，Gradle wrapper `9.2.1`，Java 21。
- mod id `aeroportal`，Java 包 `com.aeroportal`，版本 `0.1.0`。
- `src/main/java/com/aeroportal/` 下**任何文件都不得出现 `dev.ryanhcode.sable`**（M2 才引入，且只能出现在 `compat/sable/`）。
- **不使用 Mixin**；若某任务认为必须用，先停下并回写规格 §4.3。
- 所有坐标与姿态运算使用 `double`（`org.joml.Vector3d` / `Quaterniond`），只在提交给 Minecraft 实体时转 `Vec3`。
- 构建与测试一律在远程机构建：`ssh guili@192.168.1.8`，工作目录 `~/MCDev/aeroportal`，`JAVA_HOME=~/.sdkman/candidates/java/21-tem`。
- 每次构建前先同步：`scripts/sync-remote.ps1`。

## 审查重点（Review Focus）

1. **实体恰好落在门平面上（`|d| < 1e-7`）**：不得传送，也不得永远卡住——下一 tick 必须能正常判定。对应测试：任务 4 的 `testCoincidentPointDoesNotCross`。
2. **极快实体（单 tick 位移 > 门尺寸）**：跨越判定必须用线段与平面求交，而不是只看两端符号，否则高速抛射物会漏传。对应测试：任务 4 的 `testFastProjectileCrossing`。
3. **双向一致性**：A→B 再 B→A 必须回到原位置与原速度（相对误差 < 1e-9），否则玩家会被越传越偏。对应测试：任务 3 的 `testRoundTripIsIdentity`。
4. **跨维度传送时目标位置未加载**：不得把实体丢进未加载区块导致无限下落。对应测试：任务 6 的 `testTeleportForcesChunkLoad`（断言目标区块被加入 ticket）。
5. **冷却期内反复跨越**：同一实体连续穿过不得产生乒乓传送。对应测试：任务 6 的 `testCooldownBlocksPingPong`。

---

## 文件结构

| 路径 | 职责 |
|---|---|
| `build.gradle`, `settings.gradle`, `gradle.properties` | 构建与坐标 |
| `src/main/java/com/aeroportal/AeroPortals.java` | `@Mod` 入口、注册表、事件挂载 |
| `src/main/java/com/aeroportal/portal/PortalGeometry.java` | 门的几何：局部坐标、法向、矩形包含 |
| `src/main/java/com/aeroportal/portal/PortalTransform.java` | 位置/速度/朝向映射（纯函数） |
| `src/main/java/com/aeroportal/portal/PortalCrossingDetector.java` | 线段与门面求交 |
| `src/main/java/com/aeroportal/portal/FrameSpace.java` | 坐标系（World / SubLevel） |
| `src/main/java/com/aeroportal/portal/PortalEndpoint.java` | 门的一侧 |
| `src/main/java/com/aeroportal/portal/PortalLink.java` | 一对门 |
| `src/main/java/com/aeroportal/portal/Pose.java` | 姿态 `(position, rotation)`，坐标与旋转的唯一载体 |
| `src/main/java/com/aeroportal/portal/PortalLinkManager.java` | 内存索引 + 世界姿态解析 |
| `src/main/java/com/aeroportal/frame/PortalFrameProvider.java` | 姿态提供者接口（M2 的接入点） |
| `src/main/java/com/aeroportal/frame/WorldFrameProvider.java` | 静态实现 |
| `src/main/java/com/aeroportal/data/PortalSavedData.java` | 存档持久化 |
| `src/main/java/com/aeroportal/teleport/FrameVelocity.java` | 刚体线速度/角速度/质心 |
| `src/main/java/com/aeroportal/teleport/PortalTeleportService.java` | 服务端扫描与传送 |
| `src/main/java/com/aeroportal/command/AeroPortalsCommand.java` | `/aeroportal` 调试命令 |
| `src/main/java/com/aeroportal/gametest/PortalTeleportGameTest.java` | 端到端 GameTest |
| `src/test/java/com/aeroportal/portal/*.java` | 纯数学 JUnit |
| `scripts/sync-remote.ps1` | 本地→远程同步 |
| `scripts/gen_structure.py` | 生成 GameTest 结构 `.nbt` |

---

### 任务 1：项目骨架与远程构建链路

**文件：**
- 创建：`build.gradle`、`settings.gradle`、`gradle.properties`、`gradle/wrapper/*`、`src/main/java/com/aeroportal/AeroPortals.java`、`src/main/resources/META-INF/neoforge.mods.toml`、`scripts/sync-remote.ps1`、`.gitignore`

- [ ] **步骤 1：用 mc_scaffold 生成骨架**

调用 `mc_scaffold(platform="neoforge", targetDir="D:\\mc-mod\\aeroportal", name="aeroportal", packageName="com.aeroportal", minecraftVersion="1.21.1", javaVersion=21)`。若目标目录非空（已有 `docs/` 与 `.git/`），先临时移到 `docs.tmp`，生成后移回。

- [ ] **步骤 2：把坐标钉到规格值**

`gradle.properties` 必须包含：`mod_id=aeroportal`、`mod_version=0.1.0`、`minecraft_version=1.21.1`、`neo_version=21.1.249`。`gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl` 指向 `gradle-9.2.1-bin.zip`。

- [ ] **步骤 3：补齐 1.21.1 必需的元数据字段**

`neoforge.mods.toml` 的 `[[mods]]` 段必须含 `modLoader="javafml"` 与 `loaderVersion="[1,)"`——1.21.1 缺这两个字段客户端直接拒载（`Missing ModLoader`）。

- [ ] **步骤 4：写同步脚本**

`scripts/sync-remote.ps1`：用 `tar` 打包（排除 `.git`、`build`、`.gradle`）后通过 `ssh` 解包到 `guili@192.168.1.8:~/MCDev/aeroportal`，末尾输出远程 `ls` 结果。

- [ ] **步骤 5：远程构建验证**

运行：`powershell -File scripts/sync-remote.ps1` 然后
`ssh guili@192.168.1.8 "cd ~/MCDev/aeroportal && JAVA_HOME=~/.sdkman/candidates/java/21-tem ./gradlew build --console=plain"`
预期：`BUILD SUCCESSFUL`，产物 `build/libs/aeroportal-0.1.0.jar` 存在。

- [ ] **步骤 6：Commit**

```bash
git add -A && git commit -m "chore: scaffold aeroportal for NeoForge 1.21.1"
```

---

### 任务 2：PortalGeometry 纯数学

**文件：**
- 创建：`src/main/java/com/aeroportal/portal/PortalGeometry.java`
- 测试：`src/test/java/com/aeroportal/portal/PortalGeometryTest.java`

- [ ] **步骤 1：编写失败的测试**

```java
@Test void testLocalRoundTrip() {
    var g = new PortalGeometry(new Vector3d(1, 2, 3), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var p = new Vector3d(1.5, 3.0, 5.0);
    assertEquals(0.0, g.toLocal(p).distance(g.fromLocal(g.toLocal(p))), 1e-12);
}
@Test void testSignedDistanceSign() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    assertEquals(-4.0, g.signedDistance(new Vector3d(0, 0, -4)), 1e-12);
}
@Test void testContainsLocalBoundaries() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    assertTrue(g.containsLocal(0, 0));
    assertTrue(g.containsLocal(2, 3));
    assertFalse(g.containsLocal(-1e-9, 0));
    assertFalse(g.containsLocal(2 + 1e-9, 0));
}
```

- [ ] **步骤 2：运行测试验证失败**

运行：`ssh guili@192.168.1.8 "cd ~/MCDev/aeroportal && JAVA_HOME=~/.sdkman/candidates/java/21-tem ./gradlew test --tests '*PortalGeometryTest*'"`
预期：编译失败，`cannot find symbol: class PortalGeometry`。

- [ ] **步骤 3：实现 `PortalGeometry`**

```java
public record PortalGeometry(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height) {
    public Vector3d normal();            // axisW × axisH，归一化
    public double signedDistance(Vector3d p);
    public Vector3d toLocal(Vector3d p); // (u, v, d)
    public Vector3d fromLocal(Vector3d local);
    public boolean containsLocal(double u, double v);
}
```

构造器内校验 `axisW`/`axisH` 已归一化且互相垂直（`IllegalArgumentException` 否则）；`normal()` 每次返回新对象，避免可变共享。

- [ ] **步骤 4：运行测试验证通过**

预期：`BUILD SUCCESSFUL`，3 个测试通过。

- [ ] **步骤 5：Commit**

---

### 任务 3：PortalTransform 位置/速度/朝向映射

**文件：**
- 创建：`src/main/java/com/aeroportal/portal/PortalTransform.java`、`src/main/java/com/aeroportal/teleport/FrameVelocity.java`
- 测试：`src/test/java/com/aeroportal/portal/PortalTransformTest.java`

- [ ] **步骤 1：编写失败的测试**

```java
@Test void testRoundTripIsIdentity() {
    var a = new PortalGeometry(new Vector3d(0,0,0), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var b = new PortalGeometry(new Vector3d(100,50,0), new Vector3d(0,0,1), new Vector3d(0,1,0), 2, 3);
    var p = new Vector3d(1.0, 2.0, -3.0);
    var there = PortalTransform.mapPosition(a, b, p);
    var back  = PortalTransform.mapPosition(b, a, there);
    assertEquals(0.0, back.distance(p), 1e-9);
}
@Test void testStaticFrameVelocityUnchanged() {
    // 静止门：速度只做旋转，不叠加参考系速度
    var a = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var b = new PortalGeometry(new Vector3d(), new Vector3d(0,0,1), new Vector3d(0,1,0), 2, 3);
    var v = new Vector3d(0, 0, -10);
    var out = PortalTransform.mapVelocity(a, b, v, FrameVelocity.ZERO);
    assertEquals(10.0, out.length(), 1e-9);
}
@Test void testRotationIsProper() {
    // 必须是刚体旋转（det == +1），不能是镜像（det == -1）
    var a = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var b = new PortalGeometry(new Vector3d(10,0,0), new Vector3d(-1,0,0), new Vector3d(0,1,0), 2, 3);
    var m = new Matrix3d().rotation(PortalTransform.rotationBetween(a, b));
    assertEquals(1.0, m.determinant(), 1e-9);
}
@Test void testWidthMirrorSemantics() {
    // 从 A 正面进、从 B 正面出：u' = width - u，v' = v，d' = -d
    var a = new PortalGeometry(new Vector3d(0,0,0), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var b = new PortalGeometry(new Vector3d(10,0,0), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var local = new Vector3d(0.25, 1.0, 0.5);          // u=0.25, v=1, d=0.5
    var mapped = b.toLocal(PortalTransform.mapPosition(a, b, a.fromLocal(local)));
    assertEquals(1.75, mapped.x, 1e-9);                 // width - u
    assertEquals(1.0,  mapped.y, 1e-9);                 // v 不变
    assertEquals(-0.5, mapped.z, 1e-9);                 // d 取反
}
@Test void testFrameVelocityIsAdded() {
    var a = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var b = new PortalGeometry(new Vector3d(0,0,0), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var frame = new FrameVelocity(new Vector3d(0, 0, -30), new Vector3d(), new Vector3d());
    var out = PortalTransform.mapVelocity(a, b, new Vector3d(), frame);
    assertEquals(-30.0, out.z(), 1e-9);
}
```

- [ ] **步骤 2：运行测试验证失败**（同上命令，预期 `cannot find symbol`）

- [ ] **步骤 3：实现**

```java
public final class PortalTransform {
    public static Vector3d mapPosition(PortalGeometry src, PortalGeometry dst, Vector3d p);
    public static Vector3d mapVelocity(PortalGeometry src, PortalGeometry dst, Vector3d v, FrameVelocity frame);
    public static Quaterniond mapRotation(PortalGeometry src, PortalGeometry dst, Quaterniond q);
    public static Quaterniond rotationBetween(PortalGeometry src, PortalGeometry dst);
}
public record FrameVelocity(Vector3d linear, Vector3d angular, Vector3d center) {
    public static final FrameVelocity ZERO = new FrameVelocity(new Vector3d(), new Vector3d(), new Vector3d());
    public Vector3d at(Vector3d worldPoint); // linear + angular × (worldPoint - center)
}
```

映射规则（规格 §3.3，已按评审修正）：`(u,v,d) → (width-u, v, -d)`，即绕 `axisH` 旋转 180°。
**为什么不是 `(u,v,-d)`**：两侧基底都按右手系定义时，`(u,v,d)→(u,v,-d)` 的线性部分行列式为 `-1`，是镜像反射而非刚体旋转——玩家过门后左右手会互换。绕 `axisH` 转 180°（`W→-W, H→H, N→-N`）行列式为 `+1`，且满足「从 A 正面进、从 B 正面出」。
速度先在本侧参考系叠加 `frame.at(p)`，再整体旋转到目标侧。
`rotationBetween(a, b)` 返回的四元数必须与位置映射使用同一个旋转，三者（位置/速度/朝向）共用一套基底，不允许各算各的。

- [ ] **步骤 4：运行测试验证通过**

- [ ] **步骤 5：Commit**

---

### 任务 4：PortalCrossingDetector 线段求交

**文件：**
- 创建：`src/main/java/com/aeroportal/portal/PortalCrossingDetector.java`
- 测试：`src/test/java/com/aeroportal/portal/PortalCrossingDetectorTest.java`

- [ ] **步骤 1：编写失败的测试**

```java
@Test void testSimpleCrossing() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    var hit = PortalCrossingDetector.detect(g, new Vector3d(1, 1, 2), new Vector3d(1, 1, -2));
    assertTrue(hit.isPresent());
    assertEquals(0.0, hit.get().point().z(), 1e-9);
}
@Test void testCoincidentPointDoesNotCross() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1,1,0), new Vector3d(1,1,0)).isEmpty());
}
@Test void testFastProjectileCrossing() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1,1,500), new Vector3d(1,1,-500)).isPresent());
}
@Test void testCrossingOutsideRectIsIgnored() {
    var g = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3);
    assertTrue(PortalCrossingDetector.detect(g, new Vector3d(9, 1, 2), new Vector3d(9, 1, -2)).isEmpty());
}
```

- [ ] **步骤 2：运行测试验证失败**

- [ ] **步骤 3：实现**

```java
public record Crossing(Vector3d point, Vector3d local) {}
public final class PortalCrossingDetector {
    public static Optional<Crossing> detect(PortalGeometry portal, Vector3d previous, Vector3d current);
}
```

用线段与平面参数求交（`t = d0 / (d0 - d1)`），交点再判 `containsLocal`；`d0 == d1` 时直接返回空。

- [ ] **步骤 4：运行测试验证通过**

- [ ] **步骤 5：Commit**

---

### 任务 5：数据模型、存档与配置

**文件：**
- 创建：`FrameSpace.java`、`PortalEndpoint.java`、`PortalLink.java`、`PortalLinkManager.java`、`frame/PortalFrameProvider.java`、`frame/WorldFrameProvider.java`、`data/PortalSavedData.java`、`config/AeroPortalsConfig.java`
- 测试：`src/test/java/com/aeroportal/portal/PortalLinkSerializationTest.java`

- [ ] **步骤 1：编写失败的测试**（序列化往返）

```java
@Test void testLinkCodecRoundTrip() {
    var link = PortalLink.of(UUID.fromString("00000000-0000-0000-0000-000000000001"),
        PortalEndpoint.world(new Vector3d(1,2,3), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3),
        PortalEndpoint.world(new Vector3d(9,2,3), new Vector3d(1,0,0), new Vector3d(0,1,0), 2, 3),
        OVERWORLD_KEY, NETHER_KEY);
    var tag = link.toTag();
    assertEquals(link, PortalLink.fromTag(tag));
}
```

- [ ] **步骤 2：运行测试验证失败**

- [ ] **步骤 3：实现**

测试里的维度键必须用 `ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"))` 构造，**不能直接引用 `Level.OVERWORLD`**——纯 JUnit 环境没有跑 `Bootstrap`，加载 `Level` 类会触发静态初始化并抛 `ExceptionInInitializerError`。

```java
public sealed interface FrameSpace { record World() implements FrameSpace {} record SubLevel(UUID id) implements FrameSpace {} }
public record PortalEndpoint(FrameSpace space, Vector3d localOrigin, Vector3d axisW, Vector3d axisH, double width, double height) {
    public static PortalEndpoint world(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height);
    public PortalGeometry resolve(PortalFrameProvider provider); // 由 provider 给出世界姿态
    public CompoundTag toTag(); public static PortalEndpoint fromTag(CompoundTag tag);
}
public record PortalLink(UUID id, PortalEndpoint a, PortalEndpoint b, ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
    public static PortalLink of(...); public CompoundTag toTag(); public static PortalLink fromTag(CompoundTag tag);
}
public interface PortalFrameProvider { Optional<Pose> poseOf(FrameSpace space); }   // Pose = (Vector3d position, Quaterniond rotation)
public final class WorldFrameProvider implements PortalFrameProvider { /* World → identity pose */ }
public final class PortalSavedData extends SavedData { /* Map<UUID, PortalLink> */ }
```

`AeroPortalsConfig` 暴露规格 §10 的五个键（`enableCrossDimension`、`viewRadiusChunks`、`maxVisiblePortals`、`nestedRenderDepth`、`teleportCooldownTicks`）。

- [ ] **步骤 4：运行测试验证通过**

- [ ] **步骤 5：Commit**

---

### 任务 6：服务端传送服务

**文件：**
- 创建：`teleport/TeleportCooldown.java`、`teleport/PortalTeleportService.java`
- 测试：`src/test/java/com/aeroportal/teleport/TeleportCooldownTest.java`

- [ ] **步骤 1：编写失败的测试（冷却逻辑抽成纯类，避免为它拉起服务器）**

```java
@Test void testCooldownBlocksPingPong() {
    var id = UUID.randomUUID();
    var cd = new TeleportCooldown(10);
    assertTrue(cd.tryConsume(id, 100L));
    assertFalse(cd.tryConsume(id, 105L));
    assertTrue(cd.tryConsume(id, 111L));
}
```

- [ ] **步骤 2：运行测试验证失败**（预期 `cannot find symbol: class TeleportCooldown`）

- [ ] **步骤 3：实现 `TeleportCooldown` 与 `PortalTeleportService`**

```java
public final class TeleportCooldown {
    public TeleportCooldown(int cooldownTicks);
    public boolean tryConsume(UUID entityId, long gameTime);
    public void forget(UUID entityId);
}
```

```java
public final class PortalTeleportService {
    public void onServerTick(ServerTickEvent.Post event);
    private void checkEntity(ServerLevel level, Entity entity);
    private void teleport(ServerLevel from, Entity entity, PortalLink link, Crossing crossing);
}
```

要点（每条都是规格要求）：

- **首次采样**：`Map<UUID, Vector3d>` 里没有该实体时，只记录当前位置并 `continue`，**不得**用 `(0,0,0)` 当上一 tick 位置——否则世界原点附近的门会把全图新生成实体吸过去。
- **传送后立刻刷新缓存**：把该 UUID 的「上一 tick 位置」改成 B 侧新坐标（或直接移除条目让下一 tick 重新采样）。不刷新的话，下一 tick 的线段会横跨半个世界，中途穿过别的门就会产生幽灵传送。
- **冷却**统一走 `TeleportCooldown`（本任务已实现并有单测），不要在 service 里再写一份。
- **剪枝**：不要全量扫 `level.getAllEntities()`。每 tick 对每扇门取一个 AABB（门包围盒按最大实体速度外扩，至少 1 格），用 `level.getEntitiesOfClass(Entity.class, aabb)` 取候选，再做精确求交。这比建 ChunkPos 索引简单、同样有效；M1 不引入空间索引结构。
- **跨维度**：用 `entity.changeDimension(new DimensionTransition(serverLevel, pos, velocity, yRot, xRot, PostDimensionTransition.DO_NOTHING))`（`net.minecraft.world.level.portal.DimensionTransition`，1.21.1 已核对存在），位置与速度一步到位，不用传送后再 `setPos`。传送前先 `getChunkSource().addRegionTicket` 预载目标区块。
- **朝向写回**：四元数转 `(yRot, xRot)` 欧拉角后再写。`LivingEntity` 还要 `setYHeadRot` / `setYBodyRot`；`ServerPlayer` 走 `teleportTo(ServerLevel, x, y, z, yRot, xRot)`（1.21.1 签名已核对），否则客户端视角不会瞬间转向。
- **乘客与坐骑**：先递归传送 `entity.getPassengers()`，再传送本体，保持 `startRiding` 关系（规格 §7.3）。
- 实体尺寸大于门时仍传送，但记录一次 debug 日志（规格 §7.3，v1 不做体积裁剪）。

- [ ] **步骤 4：运行 `./gradlew compileJava` 验证编译通过**

- [ ] **步骤 5：Commit**

---

### 任务 7：调试命令

**文件：**
- 创建：`command/AeroPortalsCommand.java`

- [ ] **步骤 1：编写失败的测试**（`src/test/java/com/aeroportal/command/CommandParseTest.java`，只测参数解析，不启动服务器）

```java
@Test void testParseCreate() {
    var r = AeroPortalsCommand.parseCreate(new String[]{"0", "64", "0", "0", "64", "10"}).orElseThrow();
    assertEquals(new BlockPos(0, 64, 0), r.a());
    assertEquals(new BlockPos(0, 64, 10), r.b());
}
@Test void testParseCreateRejectsTooFewArgs() {
    assertTrue(AeroPortalsCommand.parseCreate(new String[]{"0", "64"}).isEmpty());
}
```

- [ ] **步骤 2：运行测试验证失败**

- [ ] **步骤 3：实现**

子命令：`/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing]`、`/aeroportal list`、`/aeroportal remove <id>`。注册到 `RegisterCommandsEvent`，权限等级 2。

**朝向**：`facing` 省略时取执行者当前水平朝向（`Direction.fromYRot(player.getYRot())`）作为门法向，`axisH` 固定为世界 `+Y`，`axisW = axisH × normal`。两扇门默认都朝北会让手工测试时“从哪面进”难以判断，因此 create 时在聊天栏回显每扇门的法向与中心坐标。

- [ ] **步骤 4：运行测试验证通过**

- [ ] **步骤 5：Commit**

---

### 任务 8：GameTest 端到端与结构资产

**文件：**
- 创建：`scripts/gen_structure.py`、`src/main/resources/data/aeroportal/structure/portal_platform.nbt`
- 修改：`src/main/java/com/aeroportal/gametest/PortalTeleportGameTest.java`

- [ ] **步骤 1：生成结构文件**

`scripts/gen_structure.py` 用 `gzip` + 手写 NBT 生成 5×5×5 石台：根 compound 含 `size`（`[5,5,5]`）、`palette`（一项 `minecraft:stone`）、`blocks`（25 个位于 y=0 的方块）、`DataVersion=3955`（1.21.1 的数据版本，已核对：1.21.1 = 3955）。

- [ ] **步骤 2：编写失败的 GameTest**

```java
@GameTest(template = "portal_platform", timeoutTicks = 200)
public static void testStaticPortalTeleportsEntity(GameTestHelper helper) {
    // 在结构内放置两扇相对的门，生成一个物品实体，tick 后断言它出现在对侧
}
```

- [ ] **步骤 3：运行验证失败**

运行：`ssh guili@192.168.1.8 "cd ~/MCDev/aeroportal && JAVA_HOME=~/.sdkman/candidates/java/21-tem ./gradlew runGameTestServer --console=plain"`
预期：`portal_platform` 找不到或断言失败。

- [ ] **步骤 4：补齐实现直到通过**

两个测试：

1. `testStaticPortalTeleportsEntity`：实体位置跨越到对侧 3 格内、`deltaMovement` 方向翻转、冷却期内不重复触发。
2. `testTeleportForcesChunkLoad`：跨维度门传送后，断言 `serverLevel.getChunkSource().hasChunk(cx, cz)` 为真（对应审查重点 4——不得把实体丢进未加载区块）。

- [ ] **步骤 5：运行验证通过**

预期：`All required tests passed`，退出码 0。

- [ ] **步骤 6：Commit**

---

## 完成标准

- `./gradlew build` 在远程机成功；
- `./gradlew test` 全部 JUnit 通过（任务 2/3/4/5/7）；
- `./gradlew runGameTestServer` 至少 1 个 required 测试通过（任务 8）；
- 调试命令可在单人世界手工验证：建一对门、丢一个物品过去、看它出现在对侧；
- 代码中 `grep -r "ryanhcode" src/` 无结果。

---

## 实现偏差记录（M1 落地后回填，2026-11-30）

执行过程中与计划不符、且已确认更正确的部分：

1. **`FrameVelocity` 放在 `com.aeroportal.portal` 而不是 `teleport`**。放在 teleport 会让 `PortalTransform` 反向依赖 teleport，破坏 §4.2 的单向依赖约束。
2. **`mapVelocity` 签名改为两侧参考系**：`mapVelocity(src, dst, p, v, srcFrame, dstFrame)`，语义是 `v' = R(v - srcFrame.at(p)) + dstFrame.at(p')`。原计划的单参数写法在物理上少减了出发侧参考系速度，会表现为"船在飞、人过门后仍带着船速"。
3. **GameTest 结构文件名必须带测试类前缀**：Minecraft 把 `@GameTest(template = "x")` 解析为 `<modid>:<testclass 小写>.<x>`，所以文件是 `data/aeroportal/structure/portalteleportgametest.portal_platform.nbt`。
4. **NBT 手写要点**：`ListTag` 的元素只写 payload（无 type 字节、无名字），根标签才带 type+name。写错会得到 `ReportedNbtException: Loading NBT data`。
5. **构建脚本需要两处补充**：`neoForge { unitTest { enable(); testedMod = mods."aeroportal" } }` 让 test 源集拿到 Minecraft classpath；`runs { gameTestServer { type = "gameTestServer" } }` 才会生成 `runGameTestServer` 任务。
6. **GameTest 里不要依赖 `spawnItem` 的相对坐标**：实测位置与预期不符；改为先 `spawnItem` 再 `setPos` 到由 `absolutePos` 推导的绝对坐标，并用 `succeedWhen` 轮询而不是 `runAfterDelay`。
