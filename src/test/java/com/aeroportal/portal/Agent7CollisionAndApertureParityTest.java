package com.aeroportal.portal;

import com.aeroportal.client.PortalApertureClipMath;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本轮性能优化后的碰撞投影 / 粗筛汇总 / 穿门射线 / 孔径格采样的确定性与契约不变量测试。
 * 纯无头 JUnit：不启动 Minecraft、不引用 {@code Level.OVERWORLD} 常量（避免 Level 静态初始化）。
 */
class Agent7CollisionAndApertureParityTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    private static PortalGeometry randomGeometry(Random rng, double cx, double cy, double cz) {
        Quaterniond q = new Quaterniond().rotateY(rng.nextDouble() * Math.PI * 2.0)
                .rotateX((rng.nextDouble() - 0.5) * 1.4);
        Vector3d w = q.transform(new Vector3d(1, 0, 0)).normalize();
        Vector3d h = q.transform(new Vector3d(0, 1, 0)).normalize();
        h.fma(-h.dot(w), w).normalize();
        return new PortalGeometry(new Vector3d(cx, cy, cz), w, h,
                1.0 + rng.nextDouble() * 5.0, 1.0 + rng.nextDouble() * 5.0);
    }

    @Test
    void crossPortalCollisionProjectIsDeterministicAndRespectsShapeCap() {
        Random rng = new Random(20261224L);
        for (int t = 0; t < 200; t++) {
            PortalGeometry src = new PortalGeometry(new Vector3d(0, 64, 0),
                    new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 6, 6);
            PortalGeometry dst = randomGeometry(rng, 10 + rng.nextDouble() * 15, 60 + rng.nextDouble() * 6, 10);
            AABB box = new AABB(1.0 + rng.nextDouble() * 3, 64.5, 0.2, 1.6 + rng.nextDouble() * 3, 66.3, 0.8);
            final int salt = t;
            final int mode = t % 4;
            CrossPortalCollision.BlockBoxSampler samplerA = makeSampler(mode, salt, null);
            CrossPortalCollision.BlockBoxSampler samplerB = makeSampler(mode, salt, null);

            List<AABB> first = CrossPortalCollision.project(src, dst, box, samplerA);
            List<AABB> second = CrossPortalCollision.project(src, dst, box, samplerB);
            assertEquals(first, second, "相同输入下 project 输出列表（顺序与值）必须 100% 确定一致");
            assertTrue(first.size() <= CrossPortalCollision.MAX_SHAPES,
                    "单次 project 产出的形状数不得超过 MAX_SHAPES");
            for (AABB a : first) {
                assertFalse(a.hasNaN(), "投影盒不得包含 NaN");
            }
        }
    }

    private static CrossPortalCollision.BlockBoxSampler makeSampler(int mode, int salt, List<Long> visitLog) {
        return (pos, sink) -> {
            if (visitLog != null) visitLog.add(pos.asLong());
            if (mode == 0) return; // 纯空气
            if (mode == 1) {
                if (pos.getY() % 3 == 0) {
                    sink.accept(new AABB(pos.getX(), pos.getY(), pos.getZ(),
                            pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0));
                }
            } else if (mode == 2) {
                if (((pos.getX() * 31 + pos.getZ() * 17 + salt) & 3) == 0) {
                    sink.accept(new AABB(pos.getX() + 0.1, pos.getY(), pos.getZ(),
                            pos.getX() + 0.9, pos.getY() + 0.8, pos.getZ() + 0.9));
                }
            } else {
                // 密集双盒场景测试 MAX_SHAPES 截断
                sink.accept(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1));
                sink.accept(new AABB(pos.getX() + 0.2, pos.getY() + 0.2, pos.getZ() + 0.2,
                        pos.getX() + 0.8, pos.getY() + 0.8, pos.getZ() + 0.8));
            }
        };
    }

    @Test
    void collisionCollectShapesLoopMatchesBaselineOrderAndSamplerVisits() {
        Random rng = new Random(998877L);
        PortalFrameProvider frames = space -> Optional.of(Pose.IDENTITY);

        for (int t = 0; t < 1_000; t++) {
            List<PortalLink> links = new ArrayList<>();
            int count = rng.nextInt(6);
            for (int i = 0; i < count; i++) {
                // 在实体附近放置部分可达门
                double z = -1.0 + rng.nextDouble() * 4.0;
                double x = (rng.nextDouble() - 0.5) * 8.0;
                PortalEndpoint a = PortalEndpoint.world(new Vector3d(x, 64, z),
                        new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 4);
                PortalEndpoint b = PortalEndpoint.world(new Vector3d(20 + x, 64, z),
                        new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4, 4);
                links.add(PortalLink.of(new UUID(7, t * 10L + i), a, b, OVERWORLD, OVERWORLD));
            }
            if (t % 10 == 0) links.add(null); // 测试 null 记录容错与遍历顺序
            AABB box = new AABB(0.5, 64.2, -0.3, 1.1, 65.8, 0.3);
            Vec3 movement = new Vec3(0.02, -0.05, -0.2);
            int salt = t;

            List<Long> visitsA = new ArrayList<>();
            List<Long> visitsB = new ArrayList<>();
            List<VoxelShape> got = CrossPortalCollisionQuery.collectShapes(
                    links, frames, makeSampler(t % 4, salt, visitsA), box, movement);
            List<VoxelShape> baselineShapes = baselineCollectShapes(links, frames, makeSampler(t % 4, salt, visitsB), box, movement);

            assertEquals(visitsA, visitsB, "优化后 sampler 方块访问序列必须与基线完全一致（顺序也不变）");
            assertEquals(toAabbList(baselineShapes).size(), toAabbList(got).size(), "输出形状总 AABB 数一致");
            assertTrue(voxelShapeBoxesEqual(baselineShapes, got),
                    "collectShapes 返回的所有 VoxelShape AABB 值与顺序必须与基线一致");
        }
    }

    private static List<List<AABB>> toAabbList(List<VoxelShape> shapes) {
        List<List<AABB>> out = new ArrayList<>(shapes.size());
        for (VoxelShape s : shapes) {
            assertNotNull(s);
            out.add(s.toAabbs());
        }
        return out;
    }

    private static boolean voxelShapeBoxesEqual(List<VoxelShape> a, List<VoxelShape> b) {
        if (a.size() != b.size()) return false;
        List<List<AABB>> la = toAabbList(a), lb = toAabbList(b);
        return la.equals(lb);
    }

    /** 基线遍历与双重 add 语义的独立内联参考（用公开 project 计算每个方向） */
    private static List<VoxelShape> baselineCollectShapes(List<PortalLink> links, PortalFrameProvider provider,
                                                          CrossPortalCollision.BlockBoxSampler sampler,
                                                          AABB box, Vec3 movement) {
        double cx = (box.minX + box.maxX) * 0.5, cy = (box.minY + box.maxY) * 0.5, cz = (box.minZ + box.maxZ) * 0.5;
        List<VoxelShape> shapes = null;
        for (PortalLink link : links) {
            if (link == null) continue;
            if (!CrossPortalCollisionQuery.coarseHit(link.a(), cx, cy, cz, movement)
                    && !CrossPortalCollisionQuery.coarseHit(link.b(), cx, cy, cz, movement)) {
                continue;
            }
            if (shapes == null) shapes = new ArrayList<>();
            refAdd(provider, link.a(), link.b(), cx, cy, cz, movement, box, sampler, shapes);
            refAdd(provider, link.b(), link.a(), cx, cy, cz, movement, box, sampler, shapes);
            if (shapes.size() >= CrossPortalCollision.MAX_SHAPES) break;
        }
        return shapes == null ? List.of() : shapes;
    }

    private static void refAdd(PortalFrameProvider provider, PortalEndpoint sourceEndpoint, PortalEndpoint targetEndpoint,
                               double cx, double cy, double cz, Vec3 movement, AABB box,
                               CrossPortalCollision.BlockBoxSampler sampler, List<VoxelShape> out) {
        if (!CrossPortalCollisionQuery.coarseHit(sourceEndpoint, cx, cy, cz, movement)
                || !(targetEndpoint.space() instanceof FrameSpace.World)) return;
        PortalGeometry source = sourceEndpoint.resolve(provider);
        if (!CrossPortalCollision.isWithinEntryBand(source, box)) return;
        PortalGeometry target = targetEndpoint.resolve(provider);
        List<AABB> projected = CrossPortalCollision.project(source, target, box, sampler);
        for (AABB shape : projected) out.add(net.minecraft.world.phys.shapes.Shapes.create(shape));
    }

    @Test
    void crossPortalRayNearestMatchesBaselineOracleOver2000Rays() {
        Random rng = new Random(424242L);
        PortalFrameProvider frames = space -> Optional.of(Pose.IDENTITY);
        for (int t = 0; t < 2_000; t++) {
            List<PortalLink> links = new ArrayList<>();
            int n = 1 + rng.nextInt(8);
            for (int i = 0; i < n; i++) {
                PortalEndpoint ea = PortalEndpoint.world(new Vector3d((rng.nextDouble() - 0.5) * 20, 64, -rng.nextDouble() * 20),
                        new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2 + rng.nextInt(4), 2 + rng.nextInt(4));
                PortalEndpoint eb = PortalEndpoint.world(new Vector3d(30 + i * 5, 64, 0),
                        new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 3, 4);
                ResourceKey<Level> dimA = (i % 3 == 0) ? NETHER : OVERWORLD;
                ResourceKey<Level> dimB = (i % 4 == 0) ? NETHER : OVERWORLD;
                links.add(PortalLink.of(new UUID(99, t * 100L + i), ea, eb, dimA, dimB));
            }
            Vector3d eye = new Vector3d((rng.nextDouble() - 0.5) * 10, 65 + rng.nextDouble() * 2, rng.nextDouble() * 5);
            Vector3d look = new Vector3d((rng.nextDouble() - 0.5) * 0.8, (rng.nextDouble() - 0.5) * 0.4, -1.0)
                    .mul(0.5 + rng.nextDouble() * 2.0);
            double reach = 2.0 + rng.nextDouble() * 20.0;

            Optional<CrossPortalRay.Hit> actual = CrossPortalRay.nearest(links, frames, OVERWORLD, eye, look, reach);
            Optional<CrossPortalRay.Hit> expected = baselineNearest(links, frames, OVERWORLD, eye, look, reach);

            assertEquals(expected.isPresent(), actual.isPresent(), "nearest 命中/未命中必须与基线 oracle 一致 #" + t);
            if (expected.isPresent()) {
                CrossPortalRay.Hit e = expected.get(), a = actual.get();
                assertEquals(e.link().id(), a.link().id(), "胜出 link id 必须与基线一致");
                assertEquals(e.fromSideA(), a.fromSideA(), "胜出侧 fromSideA 必须与基线一致");
                assertEquals(0.0, e.entryPoint().distance(a.entryPoint()), 1e-12);
                assertEquals(0.0, e.exitPoint().distance(a.exitPoint()), 1e-12);
                assertEquals(0.0, e.exitDirection().distance(a.exitDirection()), 1e-12);
                assertEquals(e.entryDistance(), a.entryDistance(), 1e-12);
                assertEquals(Math.max(0.0, reach - a.entryDistance()), a.remainingReach(), 1e-12);
            }
        }
    }

    private static Optional<CrossPortalRay.Hit> baselineNearest(List<PortalLink> links, PortalFrameProvider frames,
                                                                ResourceKey<Level> eyeDim,
                                                                Vector3d eye, Vector3d look, double maxReach) {
        CrossPortalRay.Hit best = null;
        for (PortalLink link : links) {
            if (link == null) continue;
            boolean vA = link.dimA() == null || link.dimA().equals(eyeDim);
            boolean vB = link.dimB() == null || link.dimB().equals(eyeDim);
            if (!vA && !vB) continue;
            best = refCloser(best, refAttempt(link, true, vA, frames, eye, look, maxReach));
            best = refCloser(best, refAttempt(link, false, vB, frames, eye, look, maxReach));
        }
        return Optional.ofNullable(best);
    }

    private static CrossPortalRay.Hit refAttempt(PortalLink link, boolean sideA, boolean visible, PortalFrameProvider frames,
                                                 Vector3d eye, Vector3d look, double maxReach) {
        PortalEndpoint source = sideA ? link.a() : link.b();
        PortalEndpoint target = sideA ? link.b() : link.a();
        if (source == null || target == null || !visible) return null;
        try {
            PortalGeometry src = source.resolve(frames);
            PortalGeometry dst = target.resolve(frames);
            return CrossPortalRay.find(link, sideA, src, dst, eye, look, maxReach).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static CrossPortalRay.Hit refCloser(CrossPortalRay.Hit best, CrossPortalRay.Hit cand) {
        if (cand == null) return best;
        if (best == null) return cand;
        double diff = cand.entryDistance() - best.entryDistance();
        if (diff < -1.0e-9) return cand;
        if (diff > 1.0e-9) return best;
        return best.fromSideA() ? best : cand.fromSideA() ? cand : best;
    }

    @Test
    void apertureBlockAtAndIsApertureCellRespectCenteredAndNonCenteredDepth() {
        // 验证非居中整数边界平面（origin.z=10.0, normal=+Z 时格心 z=9.5 → 方块 z=9）与居中 .5 平面（格心 z=10.5 → 方块 z=10）
        PortalGeometry centered = new PortalGeometry(new Vector3d(0, 64, 10.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 4);
        PortalGeometry boundary = new PortalGeometry(new Vector3d(0, 64, 10.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 4);

        assertTrue(PortalApertureCells.isCenteredOnBlockLayer(centered));
        assertFalse(PortalApertureCells.isCenteredOnBlockLayer(boundary));

        for (int u = 0; u < 4; u++) {
            BlockPos cb = PortalApertureCells.blockAt(centered, u, 1);
            assertEquals(10, cb.getZ(), "居中平面格心应落在 z=10 方块层");
            assertEquals(cb, PortalApertureCells.blockAt(centered, u, 1, 0.0), "显式 depth=0 必须与 3 参 blockAt 一致");

            BlockPos bb = PortalApertureCells.blockAt(boundary, u, 1);
            assertEquals(9, bb.getZ(), "非居中平面格心 depth=-0.5 应落在 z=9 方块层");
            assertEquals(bb, PortalApertureCells.blockAt(boundary, u, 1, -0.5), "显式 depth=-0.5 必须与 3 参 blockAt 一致");

            assertTrue(PortalApertureClipMath.isApertureCell(centered, cb));
            assertFalse(PortalApertureClipMath.isApertureCell(centered, new BlockPos(cb.getX(), cb.getY(), 9)));
            assertTrue(PortalApertureClipMath.isApertureCell(boundary, bb));
            assertFalse(PortalApertureClipMath.isApertureCell(boundary, new BlockPos(bb.getX(), bb.getY(), 10)));
        }
    }
}
