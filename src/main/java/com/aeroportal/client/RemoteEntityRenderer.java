package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.RemoteEntityPolicy;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.Collection;
import java.util.UUID;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/**
 * 门内远端实体：把 {@link RemoteEntityStore} 里属于目标维度的镜像实体画进当前离屏 FBO。
 *
 * <p>调用方（{@link PortalRenderHook}）保证：FBO 已绑定、虚拟相机已摆到远端空间、
 * {@code view}/{@code projection} 已算好、{@code frustum} 已按虚拟相机位置
 * {@code prepare} 过。本类只做「筛 → 画」，不改渲染目标、不改相机、不改递归深度。
 *
 * <h2>为什么必须在离屏通道里画，不能塞进 {@code ClientLevel}</h2>
 * <p>客户端全程<b>只有一个</b> {@code ClientLevel}——玩家真正站着的那一个维度。
 * 远端实体一旦进了它的实体表，就变成了真正存在于玩家世界里的实体：能被拾取、能撞人、
 * 能被 F3 看见、会参与原版的追踪与光照计算。跨维度时更糟，它的坐标会被按玩家所在维度解释，
 * 于是玩家会在自己世界里看到一个凭空出现的僵尸，而门里该看到的那只反而没有。
 *
 * <p>所以远端实体只能活在 {@link RemoteEntityStore} 这张旁路表里，并在<b>同一个 FBO、
 * 同一个虚拟相机</b>下由这里补画——这正是「门内可见对侧世界」这条链路唯一允许的注入点：
 * 与远端地形共用一次离屏通道，合成到门面时天然对齐，不需要任何第二套坐标变换。
 *
 * <h2>为什么光照不能用 {@code dispatcher.getPackedLightCoords}</h2>
 * <p>那个方法走 {@code EntityRenderer#getPackedLightCoords → entity.getBlockLightLevel →
 * entity.level().getBrightness(...)}，读的是<b>实体自己的 level</b>。远端镜像的 level 只可能是
 * 玩家所在维度（客户端拿不到目标维度的 {@code ClientLevel}），跨维度时它算出来的是"玩家脚下那片
 * 方块的光照"，与门里那只实体实际站着的位置毫无关系：白天的主世界会把下界门里的僵尸照得惨白，
 * 反过来则会整片全黑。因此这里改用 {@link RemoteBlockView}（远端区块视图）在<b>远端世界坐标</b>
 * 上自算 SkyLight/BlockLight，再用 {@link LightTexture#pack} 打包。
 *
 * <p>退化路径：取光照的任何一步抛异常，退回 {@link LightTexture#FULL_BRIGHT}。
 * 理由是"亮一点"永远优于"整块全黑"——全黑会让玩家以为实体渲染整个失效，
 * 而偏亮只是一处可以事后修的光照偏差，且不影响坐标、去重、深度这些真正决定"看不看得见"的因素。
 *
 * <p>已知局限：{@code packedLight} 只是<b>采样坐标</b>，最终颜色还要乘当前绑定的 lightmap 贴图。
 * {@code RemoteDimensionLightmap} 的 scope 只包住远端地形层，所以门内实体仍在用主世界的
 * lightmap——下界实体的暖色会偏冷。补齐要把实体绘制并进同一个 scope，属于后续项；
 * 它只影响色调，不影响"实体是否出现、位置是否对齐"。
 *
 * <h2>为什么去重只能在渲染前判</h2>
 * <p>原版实体循环（{@code LevelRenderer#renderLevel} 里的 {@code entitiesForRendering()}）
 * 在离屏通道里已经把本地实体表里的实体画过一遍，而它<b>不回报画了哪些实体</b>——
 * 只有一个 {@code renderedEntities} 计数，没有 id 集合。渲染之后再想排除，只能回读像素或深度，
 * 既昂贵又不可靠。所以判据必须在 {@code dispatcher.render} 之前，用服务端 id / uuid 完成
 * （见 {@link RemoteEntityPolicy#shouldDrawMirror}）。
 *
 * <h2>状态约定</h2>
 * <p>每次 {@code dispatcher.render} 之前必须 {@code buffers.endBatch()}：实体批次里混着上一层的
 * 顶点时，投影或 FBO 一变就会串帧。整段异常一律就地吞掉（只记一次 debug），
 * <b>绝不允许</b>冒到 {@link PortalRenderHook} 的 {@code catch (Throwable)}——那里会把
 * {@code reentrancySupported} 永久关掉，一次实体渲染失败会连带整条门面链路失效。
 */
public final class RemoteEntityRenderer {

    /** {@code -Daeroportal.crossPortalDebug=true} 时每 {@value #DEBUG_INTERVAL_FRAMES} 帧打一行计数。 */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    private static final int DEBUG_INTERVAL_FRAMES = 100;

    private static int debugFrames;
    private static int debugTotal;
    private static int debugSkippedLocal;
    private static int debugSkippedFrustum;
    private static int debugSkippedDistance;
    private static int debugSkippedMissing;
    private static int debugDrawn;

    private RemoteEntityRenderer() {
    }

    /**
     * 在离屏 FBO 已绑定、虚拟相机已就位、view/projection 已算好的前提下，
     * 把该维度所有远端实体画进当前 FBO。
     *
     * @param mc          客户端单例
     * @param dimension   目标维度键（与 {@code RemoteEntityStore} 用的字符串完全一致）
     * @param camera      当前层的<b>虚拟</b>相机（渲染坐标 = 远端世界坐标 − camera.getPosition()）
     * @param view        当前层 view 矩阵（只含旋转，与 {@code LevelRenderer} 的实体路径同构）
     * @param projection  当前层 projection 矩阵（门投影，可能已斜切）
     * @param buffers     共享 {@code BufferSource}；本方法会在每次绘制前后自行 {@code endBatch}
     * @param partialTick 插值用部分 tick
     * @param frustum     按虚拟相机位置 {@code prepare} 过的视锥；{@code null} 表示跳过视锥裁剪
     * @return 实际画了几个（诊断用）
     */
    public static int renderIntoOffscreen(Minecraft mc, String dimension, Camera camera,
                                          Matrix4f view, Matrix4f projection,
                                          MultiBufferSource.BufferSource buffers,
                                          float partialTick, Frustum frustum) {
        if (mc == null || mc.level == null || dimension == null || camera == null
                || view == null || projection == null || buffers == null) {
            return 0;
        }
        Collection<RemoteEntityStore.RemoteEntity> snapshot = RemoteEntityStore.entities(dimension);
        if (snapshot.isEmpty()) {
            // 空维度直接退出：不给下面的 modelview/projection 压栈找活干。
            return 0;
        }

        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        boolean shadowsWereEnabled = mc.options.entityShadows().get();
        Vec3 eye = camera.getPosition();
        double maxDistance = maxDistanceBlocks(mc);
        boolean sameDimension = mc.level.dimension().location().toString().equals(dimension);
        // 光照与"这个维度有没有恒定环境光"都按目标维度取；同维度时 RemoteViewFactory /
        // RemoteDimensionStateCache 会自然退回本地 Level，不需要单独分支。
        ResourceKey<Level> targetDimension = dimensionKey(dimension);
        RemoteBlockView blocks = RemoteViewFactory.create(targetDimension);

        int total = 0;
        int skippedLocal = 0;
        int skippedFrustum = 0;
        int skippedDistance = 0;
        int skippedMissing = 0;
        int drawn = 0;
        boolean modelViewPushed = false;
        PortalRenderHook.ProjectionScope projectionScope = null;
        try {
            // 实体 shader 的顶点变换 = projection × modelView × pose。离屏通道进来时栈顶可能还压着
            // 主相机或上一层的矩阵（RenderLevelStageEvent 触发点就在 renderLevel 内部），
            // 必须先清空再乘本层 view，否则门内实体会叠一层主相机旋转。
            Matrix4fStack modelView = RenderSystem.getModelViewStack();
            modelView.pushMatrix();
            modelView.identity();
            modelView.mul(view);
            RenderSystem.applyModelViewMatrix();
            modelViewPushed = true;
            projectionScope = PortalRenderHook.ProjectionScope.renderSystem(
                    PortalRenderHook.ProjectionState.capture(projection, VertexSorting.DISTANCE_TO_ORIGIN));

            // 循环外调一次即可：prepare 决定名牌可见性与相机朝向，实体自身的 level 由这里指定。
            // 传 null 作为准星实体，避免把门内实体误当成本帧的准星目标。
            dispatcher.prepare(mc.level, camera, null);
            dispatcher.setRenderShadow(false);
            applyLightingDirection(mc, targetDimension);

            PoseStack pose = new PoseStack();
            for (RemoteEntityStore.RemoteEntity entry : snapshot) {
                if (entry == null) {
                    continue;
                }
                total++;
                Entity entity = entry.entity;
                if (entity == null || entity.isRemoved()) {
                    // 镜像还没建出来（未知实体类型）或已被标记移除：没有可画的模型。
                    skippedMissing++;
                    continue;
                }
                UUID uuid = entry.uuid;
                int entityId = entry.entityId;
                // 去重必须用服务端 id / uuid 查本地实体表：镜像自身的 getId() 虽然回填过服务端 id，
                // 但玩家类实体还要额外按 uuid 扫一遍（本地玩家未必落在 id 索引里，见 localPlayerPresent）。
                boolean presentInLocalLevel = sameDimension
                        && ((entityId != 0 && mc.level.getEntity(entityId) != null)
                        || localPlayerPresent(mc.level, uuid));

                double rx = entry.lerpX(partialTick);
                double ry = entry.lerpY(partialTick);
                double rz = entry.lerpZ(partialTick);
                // 虚拟相机已经摆在远端空间，所以相对坐标 = 远端世界坐标 − 相机位置。
                double px = rx - eye.x;
                double py = ry - eye.y;
                double pz = rz - eye.z;
                double distance = Math.sqrt(px * px + py * py + pz * pz);
                // 视锥按世界坐标判（Frustum#prepare 内部会减去相机位置），所以要把 AABB 平移到远端坐标。
                boolean inFrustum = frustum == null || frustum.isVisible(
                        entity.getBoundingBox().move(rx - entity.getX(), ry - entity.getY(), rz - entity.getZ()));
                if (!RemoteEntityPolicy.shouldDrawMirror(sameDimension, presentInLocalLevel, inFrustum,
                        distance, maxDistance)) {
                    if (!inFrustum) {
                        skippedFrustum++;
                    } else if (distance > maxDistance) {
                        skippedDistance++;
                    } else {
                        skippedLocal++;
                    }
                    continue;
                }

                int light = packedLight(blocks, rx, ry, rz);
                // 每次绘制前清空批次：上一实体/上一层地形残留的顶点若带着旧投影提交，
                // 会以本层的 view/projection 重新解释，表现为门内出现斜飞的碎面。
                buffers.endBatch();
                dispatcher.render(entity, px, py, pz, entry.lerpYRot(partialTick), partialTick,
                        pose, buffers, light);
                drawn++;
            }
        } catch (Throwable failure) {
            // 远端实体层是"有更好、没有也能玩"的可选层：一次失败就地降级，
            // 绝不能让异常冒到 PortalRenderHook 的 catch 里（那会永久关掉重入渲染）。
            AeroPortals.LOGGER.debug("remote entity rendering aborted dim={} drawn={}", dimension, drawn, failure);
            debugFrame(dimension, total, skippedLocal, skippedFrustum, skippedDistance, skippedMissing, drawn);
            return drawn;
        } finally {
            try {
                buffers.endBatch();
            } catch (Throwable flushFailure) {
                // 提交失败不该阻止状态还原；如实记一次即可。
                AeroPortals.LOGGER.debug("remote entity flush failed dim={}", dimension, flushFailure);
            }
            dispatcher.setRenderShadow(shadowsWereEnabled);
            if (projectionScope != null) {
                projectionScope.close();
            }
            if (modelViewPushed) {
                RenderSystem.getModelViewStack().popMatrix();
                RenderSystem.applyModelViewMatrix();
            }
        }

        debugFrame(dimension, total, skippedLocal, skippedFrustum, skippedDistance, skippedMissing, drawn);
        return drawn;
    }

    /**
     * 目标维度里「恒定环境光」时换一套方向光（下界效果），否则用常规的上下双光。
     *
     * <p>原版在 {@code LevelRenderer#renderLevel} 里每帧做同一件事，而那一步在跨维度分支里
     * 根本不会执行（我们没有重入 {@code renderLevel}）。不补这一步，门内的下界生物会用主世界的
     * 光照方向着色：正面亮、背面暗，与周围的下界地形对不上。
     *
     * <p>判据用 {@code ultraWarm} 近似 {@code effects().constantAmbientLight()}：原版只有下界
     * 同时满足这两条，而 {@code RemoteDimensionState} 只下发了前者。同维度时退回真实 Level 的效果。
     *
     * <p>不保存/还原：{@code Lighting} 的两个方向光只是 shader uniform，下一次
     * {@code renderLevel} 会重新设置；本方法返回后紧接着就是本层收尾。
     */
    private static void applyLightingDirection(Minecraft mc, ResourceKey<Level> dimension) {
        RemoteDimensionState state = dimension == null ? null : RemoteDimensionStateCache.get(dimension);
        boolean constantAmbientLight = state != null
                ? state.ultraWarm()
                : mc.level != null && mc.level.effects().constantAmbientLight();
        if (constantAmbientLight) {
            Lighting.setupNetherLevel();
        } else {
            Lighting.setupLevel();
        }
    }

    /**
     * 在远端世界坐标上算打包光照（block &lt;&lt; 4 | sky &lt;&lt; 20）。
     *
     * <p>退化路径见类注释：任何一步取不到就 {@link LightTexture#FULL_BRIGHT}。
     */
    private static int packedLight(RemoteBlockView blocks, double x, double y, double z) {
        try {
            BlockPos pos = BlockPos.containing(x, y, z);
            int sky = blocks.getBrightness(LightLayer.SKY, pos);
            int block = blocks.getBrightness(LightLayer.BLOCK, pos);
            return LightTexture.pack(block, sky);
        } catch (Throwable failure) {
            return LightTexture.FULL_BRIGHT;
        }
    }

    /**
     * 距离上限（格），与地形层共用同一语义：视距减 4 个区块，下限 32 格。
     *
     * <p>两边必须一致，否则会出现"地形画到这里、实体画到那里"的边界差——
     * 表现为门内远处一半方块、一半悬空实体。
     */
    private static double maxDistanceBlocks(Minecraft mc) {
        try {
            return RemoteTerrainRenderer.remoteReachBlocks(mc.options.getEffectiveRenderDistance());
        } catch (RuntimeException notReady) {
            // 选项还没初始化（早期帧/测试环境）：按默认视距算，别让整个门面通道因为一个读数失败而停摆。
            return RemoteTerrainRenderer.remoteReachBlocks(12);
        }
    }

    /**
     * 本地世界里是否已有同 uuid 的玩家实体。
     *
     * <p>1.21.1 的 {@code Level} / {@code ClientLevel} / {@code ServerLevel} 都<b>没有</b>
     * {@code getPlayerByUUID}（javap 核对 merged jar：服务端只剩 {@code getPlayers(Predicate)}），
     * 客户端要按 uuid 找一个玩家实体只能线性扫 {@code players()}。玩家数量是个位数，
     * 每帧一次线性扫可以忽略；而"干脆不查"会在同维度的第三人称场景里画出第二个自己。
     */
    private static boolean localPlayerPresent(ClientLevel level, UUID uuid) {
        if (uuid == null) {
            return false;
        }
        for (AbstractClientPlayer candidate : level.players()) {
            if (candidate != null && uuid.equals(candidate.getUUID())) {
                return true;
            }
        }
        return false;
    }

    /** 维度字符串 → 维度键；解析失败返回 {@code null}（{@link RemoteViewFactory} 会退化成空视图）。 */
    private static ResourceKey<Level> dimensionKey(String dimension) {
        ResourceLocation id = ResourceLocation.tryParse(dimension);
        return id == null ? null : ResourceKey.create(Registries.DIMENSION, id);
    }

    /**
     * 诊断计数：{@code -Daeroportal.crossPortalDebug=true} 时每 {@value #DEBUG_INTERVAL_FRAMES} 帧
     * 汇总一行（total/skippedLocal/skippedFrustum/drawn）。关闭时本方法立即返回，零开销。
     */
    private static void debugFrame(String dimension, int total, int skippedLocal, int skippedFrustum,
                                   int skippedDistance, int skippedMissing, int drawn) {
        if (!DEBUG) {
            return;
        }
        debugTotal += total;
        debugSkippedLocal += skippedLocal;
        debugSkippedFrustum += skippedFrustum;
        debugSkippedDistance += skippedDistance;
        debugSkippedMissing += skippedMissing;
        debugDrawn += drawn;
        if (++debugFrames < DEBUG_INTERVAL_FRAMES) {
            return;
        }
        AeroPortals.LOGGER.info("remoteEntities dim={} frames={} total={} drawn={} skippedLocal={} "
                        + "skippedFrustum={} skippedDistance={} skippedMissing={}",
                dimension, debugFrames, debugTotal, debugDrawn, debugSkippedLocal,
                debugSkippedFrustum, debugSkippedDistance, debugSkippedMissing);
        debugFrames = 0;
        debugTotal = 0;
        debugSkippedLocal = 0;
        debugSkippedFrustum = 0;
        debugSkippedDistance = 0;
        debugSkippedMissing = 0;
        debugDrawn = 0;
    }
}