# Aero Portals M3 实现计划（同维度透视渲染）

> **面向 AI 代理的工作者：** 必需子技能：subagent-driven-development 或 executing-plans。步骤用 `- [ ]` 跟踪。

**目标：** 玩家透过门面看到门另一侧的同一维度场景，边界不穿帮、门移动时不抖动。

**架构：** 把"透视"拆成纯数学层（相机变换、斜近裁剪面、屏幕包围盒）与渲染层（在 `RenderLevelStageEvent` 里做第二次世界渲染）。数学层可单测；渲染层在无显示环境下不可验证，只能人工确认。

**技术栈：** Java 21、NeoForge 21.1.249、JOML、`RenderLevelStageEvent`、无 Mixin。

**规格：** `docs/superpowers/specs/2026-11-30-aeroportal-design.md` §5

## 全局约束

- 不使用 Mixin；渲染插入点只用 `RenderLevelStageEvent`。
- 全链路 `double` 计算，只在提交矩阵时降 `float`。
- **无 xvfb**：任何渲染结论必须标注"人工验证：未做/已做"，不得用编译通过或单测通过代替。

## 审查重点

1. **相机在门后侧**：玩家站在门的背面时，不应看到透视（背面是墙）。对应测试 `testCameraBehindPortalIsRejected`。
2. **斜近裁剪面方向**：裁剪必须裁掉门框外的一切，而不是门框内的一切。对应测试 `testPointInFrontSurvives` / `testPointBehindIsClipped`。
3. **门被相机平面切到**：相机离门极近时包围盒退化，不能出现全屏闪烁。对应测试 `testDegenerateBoundsReturnsEmpty`。
4. **门移动时的抖动**：相机位置必须用 double 计算后再降 float，否则远距离船上门会抖。这条靠代码审查 + 人工。

---

### 任务 1：`PortalCameraMath` —— 虚拟相机

**文件：** 创建 `src/main/java/com/aeroportal/client/PortalCameraMath.java`，测试 `src/test/java/com/aeroportal/client/PortalCameraMathTest.java`

- [ ] **步骤 1：写失败测试**

```java
@Test void testVirtualCameraIsMirrored() {
    // 门 A 在原点朝 +Z，门 B 在 (10,0,0) 朝 +Z；相机在 A 前方 z=2
    Pose cam = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
    Pose virt = PortalCameraMath.virtualCamera(a, b, cam);
    assertEquals(11.0, virt.position().x, 1e-9);   // 沿 B 的 u 方向镜像后
    assertEquals(-2.0, virt.position().z, 1e-9);
}
@Test void testCameraBehindPortalIsRejected() {
    Pose cam = new Pose(new Vector3d(1, 1, -2), new Quaterniond());  // 背面
    assertTrue(PortalCameraMath.virtualCamera(a, b, cam) == null);
}
```

- [ ] **步骤 2：跑测试确认失败**（`./gradlew test --tests '*PortalCameraMathTest*'`）
- [ ] **步骤 3：实现** `static Pose virtualCamera(PortalGeometry src, PortalGeometry dst, Pose camera)`——复用 `PortalTransform`；相机在门的负侧时返回 `null`。
- [ ] **步骤 4：跑测试确认通过**
- [ ] **步骤 5：Commit**

### 任务 2：`ObliqueProjection` —— 斜近裁剪面

**文件：** 创建 `src/main/java/com/aeroportal/client/ObliqueProjection.java`，测试同名 Test。

- [ ] **步骤 1：写失败测试**（裁剪平面为视图空间 z = -1 时，z=-0.5 的点应被裁掉，z=-2 的点应保留）
- [ ] **步骤 2：跑测试确认失败**
- [ ] **步骤 3：实现** `static Matrix4f apply(Matrix4f projection, Vector4f planeInViewSpace)`（Lengyel 公式，修改投影矩阵第三行）
- [ ] **步骤 4：跑测试确认通过**
- [ ] **步骤 5：Commit**

### 任务 3：`PortalScreenBounds` —— scissor 矩形

**文件：** 创建 `src/main/java/com/aeroportal/client/PortalScreenBounds.java`，测试同名 Test。

- [ ] **步骤 1：写失败测试**（门四角投影到 NDC 后得到屏幕矩形；任一角在相机后方时返回空）
- [ ] **步骤 2：跑测试确认失败**
- [ ] **步骤 3：实现** `static OptionalInt` 风格的 `record Bounds(int x, int y, int w, int h)` + `static Optional<Bounds> compute(Matrix4f viewProj, PortalGeometry portal, int screenW, int screenH)`
- [ ] **步骤 4：跑测试确认通过**
- [ ] **步骤 5：Commit**

### 任务 4：渲染挂载（M3b 骨架）

**文件：** 创建 `src/main/java/com/aeroportal/client/PortalRenderHook.java`、`src/main/java/com/aeroportal/client/AeroPortalsClient.java`

- [ ] **步骤 1：注册客户端事件**（`@EventBusSubscriber(Dist.CLIENT)` + `RenderLevelStageEvent` AFTER_ENTITIES）
- [ ] **步骤 2：每帧遍历附近的门，计算虚拟相机 + 裁剪面 + scissor，在门的位置绘制一个纯色四边形作为占位**
- [ ] **步骤 3：`./gradlew compileJava` 通过**
- [ ] **步骤 4：Commit**

**任务 4 的验收只到"编译通过 + 人工确认占位四边形出现在门的位置"**。真正的二次世界渲染（M3b）依赖能否在 `RenderLevelStageEvent` 中重入 `LevelRenderer`，这需要先做可行性探针，不在本计划范围内。

---

## 完成标准

- 任务 1-3 的 JUnit 全绿（数学正确性有证据）；
- 任务 4 编译通过；
- 渲染效果标注"人工验证：未做"；
- 不含任何 Mixin。
