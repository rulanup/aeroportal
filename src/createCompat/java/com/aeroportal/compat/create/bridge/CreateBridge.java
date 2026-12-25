package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.compat.create.PortalKineticIndex;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.kinetics.base.IRotate;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.jetbrains.annotations.Nullable;

/**
 * {@link CreateCompat.Bridge} 的实现，<b>整个类只有 Create 在场时才会被加载</b>
 * （由 {@code CreateMixinPlugin#onLoad} 里 {@code new CreateBridge()} 触发）。
 *
 * <p>这里只做三件事：查表、取轴向、把结果交给 {@link PortalKineticIndex} 的纯几何计算。
 * 所有 Create 拓扑知识（谁是邻居、速度怎么算）都留在 Create 自己的 {@code RotationPropagator} 里，
 * 本类只回答「这两格是不是一对门」。
 */
final class CreateBridge implements CreateCompat.Bridge {

    private final Map<ResourceKey<Level>, Set<BlockPos>> pendingCavityRefresh = new HashMap<>();

    @Override
    public void registerTrainPackets(PayloadRegistrar registrar) {
        TrainHandoff.register(registrar);
        LiftPose.register(registrar);
        LiftArrival.register(registrar);
    }

    @Override
    public void serverStarted(MinecraftServer server) {
        CreateRailPortals.INSTANCE.start(server);
        LiftRiders.start();
    }

    @Override
    public void serverStopping(MinecraftServer server) {
        CreateRailPortals.INSTANCE.stop(server);
        TrainRiders.clear();
        LiftRiders.stop();
        LiftFloors.clear();
        LiftCalls.clear();
        pendingCavityRefresh.clear();
    }

    @Override
    public boolean protectsRail(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getBlock() instanceof com.simibubi.create.content.trains.track.ITrackBlock
                || CurvePortals.INSTANCE.owns(level, pos);
    }

    @Override
    public boolean handlesLift(Entity entity) {
        return LiftRiders.handles(entity);
    }

    /**
     * Create 全部 Contraption 实体（AbstractContraptionEntity 直接继承 Entity；普通矿车/船/玩家均不继承它）
     * 在远端实体镜像中由 EntityType.create(level) 构造时 contraption 为 null、initialized 为 false。
     * javap 核对 Create 注册的 3 种 contraption 渲染器（ContraptionEntityRenderer、
     * OrientedContraptionEntityRenderer、CarriageContraptionEntityRenderer）：shouldRender 在
     * contraption==null 或 !initialized/!validForRender 时返回 false，render 在绘制前直接 return，
     * 远端镜像画 0 个顶点却仍每 tick 同步坐标。只过滤这类空 contraption 实体；getContraption()!=null 时不过滤，
     * 普通生物/矿车/船/座椅/乘客一律返回 true。
     */
    @Override
    public boolean shouldStreamEntityMirror(Entity entity) {
        return !(entity instanceof AbstractContraptionEntity contraptionEntity)
                || contraptionEntity.getContraption() != null;
    }

    @Override
    public boolean handlesTrainTeleport(Entity entity) {
        if (entity instanceof CarriageContraptionEntity || LiftRiders.handles(entity)) {
            return true;
        }
        if (!(entity instanceof net.minecraft.world.entity.player.Player player)) {
            return false;
        }
        if (entity.level().isClientSide()) {
            return StandingTrainRiders.onSplitDeck(player);
        }
        return CreateRailPortals.INSTANCE.isArriving(entity.getUUID())
                || CreateRailPortals.INSTANCE.hasCrossings() && StandingTrainRiders.onSplitDeck(player);
    }

    @Override
    @Nullable
    public BlockPos partnerOf(Level level, BlockPos pos) {
        PortalKineticIndex.Coupling coupling = PortalKineticIndex.lookup(level, pos);
        if (coupling == null) {
            return null;
        }
        BlockPos partner = coupling.partner();
        // 对端区块没加载时不要塞进邻居表：findConnectedNeighbour 会拿它去 getBlockState，
        // 未加载区块返回 void air，虽然不崩但纯属白跑一趟 BFS。
        return level.isLoaded(partner) ? partner : null;
    }

    @Override
    public float modifier(Level level, BlockPos from, BlockPos to) {
        PortalKineticIndex.Coupling coupling = PortalKineticIndex.lookup(level, from);
        if (coupling == null || !coupling.partner().equals(to)) {
            return 0.0F;
        }
        // 同上：先 isLoaded，避免 getBlockEntity 触发区块加载
        if (!level.isLoaded(from) || !level.isLoaded(to)) {
            return 0.0F;
        }
        if (!(level.getBlockEntity(from) instanceof KineticBlockEntity source)
                || !(level.getBlockEntity(to) instanceof KineticBlockEntity target)) {
            return 0.0F;
        }
        Direction.Axis sourceAxis = rotationAxis(source);
        Direction.Axis targetAxis = rotationAxis(target);
        if (sourceAxis == null || targetAxis == null) {
            return 0.0F;
        }
        return coupling.modifier(sourceAxis, targetAxis);
    }

    /**
     * 建门 / 拆门后把两侧紧邻门平面的动能重新挂接。
     *
     * <p>拆门必须刷<b>旧</b>格子（{@code stale}）：新索引里已经没有那扇门，
     * 只刷新格子会把「刚失去对端」的那一侧留在原来的转速上。
     * {@code detachKinetics()} 会走 {@code handleRemoved} 重算网络，
     * {@code attachKinetics()} 再走 {@code handleAdded} 重新找源——两者合起来等价于「这条虚拟边没了/来了」。
     */
    @Override
    public void onLinksChanged(MinecraftServer server, Map<ResourceKey<Level>, Set<BlockPos>> stale) {
        LiftDrive.changed();
        CreateRailPortals.INSTANCE.linksChanged(server);
        Set<ResourceKey<Level>> dimensions = new HashSet<>(stale.keySet());
        dimensions.addAll(PortalKineticIndex.dimensionsInUse());
        for (ResourceKey<Level> dimension : dimensions) {
            ServerLevel level = server.getLevel(dimension);
            if (level == null) {
                continue;
            }
            Set<BlockPos> positions = new HashSet<>(stale.getOrDefault(dimension, Set.of()));
            positions.addAll(PortalKineticIndex.positions(dimension));
            for (BlockPos pos : positions) {
                // 必须先 isLoaded 再 getBlockEntity：Level#getBlockEntity 走 getChunkAt，
                // 后者是"要求加载"的语义，会顺手把两万格外的区块生成出来。
                // 本项目有 GameTest 断言"远端区块此刻必须未加载"，这里一碰就把它弄脏了。
                if (!level.isLoaded(pos)) {
                    continue;
                }
                if (level.getBlockEntity(pos) instanceof KineticBlockEntity kinetic) {
                    kinetic.detachKinetics();
                    kinetic.attachKinetics();
                }
            }
        }
    }

    @Override
    public void onCavityChanged(ServerLevel level, BlockPos source, BlockPos partner) {
        Set<BlockPos> positions = pendingCavityRefresh.computeIfAbsent(level.dimension(), ignored -> new HashSet<>());
        positions.add(source.immutable());
        positions.add(partner.immutable());
    }

    /** 两侧 BE 都已由方块放置流程创建后，再统一拆除并重建它们的 Create 网络关系。 */
    @Override
    public void tick(MinecraftServer server) {
        CreateRailPortals.INSTANCE.tick(server);
        if (server.getTickCount() % 5 == 0) TrainRiders.check(server);
        if (server.getTickCount() % 20 == 0) {
            LiftFloors.prune();
            LiftCalls.tick(server);
            LiftRiders.prune();
        }
        if (pendingCavityRefresh.isEmpty()) {
            return;
        }
        Map<ResourceKey<Level>, Set<BlockPos>> pending = new HashMap<>(pendingCavityRefresh);
        pendingCavityRefresh.clear();
        for (Map.Entry<ResourceKey<Level>, Set<BlockPos>> entry : pending.entrySet()) {
            ServerLevel level = server.getLevel(entry.getKey());
            if (level == null) {
                continue;
            }
            List<KineticBlockEntity> ready = new ArrayList<>();
            for (BlockPos pos : entry.getValue()) {
                if (level.isLoaded(pos)
                        && level.getBlockEntity(pos) instanceof KineticBlockEntity kinetic) {
                    ready.add(kinetic);
                }
            }
            for (KineticBlockEntity kinetic : ready) {
                kinetic.detachKinetics();
            }
            for (KineticBlockEntity kinetic : ready) {
                kinetic.attachKinetics();
            }
        }
    }

    @Nullable
    private static Direction.Axis rotationAxis(KineticBlockEntity be) {
        BlockState state = be.getBlockState();
        return state.getBlock() instanceof IRotate rotate ? rotate.getRotationAxis(state) : null;
    }
}
