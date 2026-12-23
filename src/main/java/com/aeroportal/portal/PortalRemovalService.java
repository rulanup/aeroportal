package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.teleport.PortalViewStreamer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/**
 * 传送门清除的<b>服务端</b>唯一实现：删存档记录 → 释放预热票据 → 停掉视区推送 → 通知客户端清理。
 *
 * <h2>为什么"删一扇门"在数据层等于"删一条有向记录"</h2>
 * <p>双向门在 {@link com.aeroportal.data.PortalSavedData} 里是两条共享 {@code pairId} 的记录：
 * {@code A→B} 与 {@code B→A}。A 门只出现在前者的<b>源</b>端点、后者的<b>目标</b>端点，
 * 所以"删掉 A 这扇物理门"精确等于删掉源端点是 A 的那一条记录。
 *
 * <h2>级联参数到底控制什么</h2>
 * <ul>
 *   <li><b>不级联（解绑）</b>：只删目标门自己的那条记录。对侧那条 {@code B→A} 留下——
 *       B 仍然能把人送到 A 的<b>坐标</b>，但整组不再是双向的，A 侧不再渲染也不再触发传送。
 *       这是"我拆了这一扇，别动对面那扇"的语义，代价是留下一条单向通道（有意为之，不是漏洞）。</li>
 *   <li><b>级联</b>：按 {@code pairId} 把两条一起删掉，整组门彻底消失。
 *       {@code clear} 与拆方块走这条路径：玩家要的是"清场"，不是"留一条只能过去不能回来的通道"。</li>
 * </ul>
 *
 * <h2>为什么删完必须显式通知 {@link PortalViewStreamer}</h2>
 * <p>流式推送器每 tick 才按"门列表里还有没有它"重算期望集合。只删记录的话，
 * 已经排队/已推送的区块要等下一 tick 的差分才被回收；而客户端那边的
 * {@link com.aeroportal.client.RemoteChunkStorage} 需要一次<b>带引用计数</b>的清理，
 * 不能整片清空——别的门可能还在共享同一片远端区块。所以这里显式调用
 * {@link PortalViewStreamer#releasePortal}，再由 {@code PortalRemovalPayload} 让客户端按剩余门重算。
 */
public final class PortalRemovalService {

    /**
     * 一次清除的结果。
     *
     * @param removedLinkIds      实际从存档删掉的记录 id（已持久化）
     * @param unboundCounterpart  非级联删除时对侧是否留下了单向记录
     */
    public record Outcome(List<UUID> removedLinkIds, boolean unboundCounterpart) {

        public int removedCount() {
            return removedLinkIds.size();
        }
    }

    public static final Outcome NOTHING = new Outcome(List.of(), false);

    private PortalRemovalService() {
    }

    /**
     * 纯函数：删这条记录时到底要删哪几条。
     *
     * <p>抽成静态纯函数是因为"删多了/删少了"都不会崩，只会让玩家下次进门时莫名其妙：
     * 删少了留下单向幽灵门，删多了把对侧门也一起抹掉。两种情况都必须钉在单测里。
     */
    public static List<UUID> recordsToRemove(PortalLink target, Collection<PortalLink> all, boolean cascade) {
        if (target == null || target.id() == null) {
            return List.of();
        }
        if (cascade) {
            return samePair(target, all);
        }
        // A one-way copy or an independent link can share coordinates. Only the selected ID belongs here.
        return List.of(target.id());
    }

    /** 非级联删除后，对侧那条记录是否还留着（= 留下了一条单向通道）。 */
    public static boolean leavesCounterpart(PortalLink target, Collection<PortalLink> all, boolean cascade) {
        if (target == null || cascade) {
            return false;
        }
        return samePair(target, all).size() > 1;
    }

    /** 同 {@code pairId} 的所有记录 id（含 {@code target} 自己）。 */
    public static List<UUID> samePair(PortalLink target, Collection<PortalLink> all) {
        List<UUID> ids = new ArrayList<>();
        if (target == null || target.id() == null) {
            return ids;
        }
        ids.add(target.id());
        if (all == null || target.pairId() == null) {
            return ids;
        }
        for (PortalLink link : all) {
            if (link == null || link.id() == null || link.id().equals(target.id())) {
                continue;
            }
            if (target.pairId().equals(link.pairId())) {
                ids.add(link.id());
            }
        }
        return ids;
    }

    /** 把一批"目标门记录 id"扩成"整组双向门记录 id"（去重，保持顺序）。 */
    public static List<UUID> expandToPairs(Collection<UUID> linkIds, Collection<PortalLink> all) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (linkIds == null || all == null) {
            return List.of();
        }
        for (UUID id : linkIds) {
            if (id == null) {
                continue;
            }
            PortalLink match = null;
            for (PortalLink link : all) {
                if (link != null && id.equals(link.id())) {
                    match = link;
                    break;
                }
            }
            ids.addAll(samePair(match, all));
        }
        return new ArrayList<>(ids);
    }

    /** 准星优先、脚下兜底地选出目标门（服务端自己算，不信任客户端上报的坐标）。 */
    public static Optional<PortalTargeting.Gate> resolveTarget(ServerPlayer player, PortalLinkManager links) {
        if (player == null || links == null) {
            return Optional.empty();
        }
        List<PortalTargeting.Gate> gates = PortalTargeting.gates(links.all(), links.frameProvider());
        Vector3d eye = new Vector3d(player.getEyePosition().x, player.getEyePosition().y, player.getEyePosition().z);
        Vector3d look = new Vector3d(player.getLookAngle().x, player.getLookAngle().y, player.getLookAngle().z);
        Vector3d feet = new Vector3d(player.getX(), player.getY(), player.getZ());
        return PortalTargeting.pick(gates, player.level().dimension(), eye, look, feet,
                PortalTargeting.DEFAULT_REACH, PortalTargeting.DEFAULT_NEAREST_RADIUS);
    }

    /** 删掉一条记录（及其级联范围），并完成全部副作用。 */
    public static Outcome remove(MinecraftServer server, PortalLinkManager links, UUID linkId, boolean cascade) {
        if (server == null || links == null || linkId == null) {
            return NOTHING;
        }
        Optional<PortalLink> maybe = links.get(linkId);
        if (maybe.isEmpty()) {
            return NOTHING;
        }
        PortalLink target = maybe.get();
        Collection<PortalLink> all = links.all();
        List<UUID> ids = recordsToRemove(target, all, cascade);
        boolean counterpart = leavesCounterpart(target, all, cascade);
        return apply(server, links, ids, counterpart, cascade);
    }

    /** 清除准星/脚下选中的那扇门。返回空表示"附近没有门"。 */
    public static Optional<Outcome> removeTargeted(ServerPlayer player, boolean cascade) {
        PortalLinkManager links = AeroPortals.links();
        if (player == null || links == null) {
            return Optional.empty();
        }
        Optional<PortalTargeting.Gate> gate = resolveTarget(player, links);
        if (gate.isEmpty()) {
            return Optional.empty();
        }
        Outcome outcome = remove(player.server, links, gate.get().linkId(), cascade);
        return outcome.removedCount() > 0 ? Optional.of(outcome) : Optional.empty();
    }

    /**
     * 按半径清场；{@code radius < 0} 表示整个当前维度。返回被清除的<b>物理门</b>数量。
     *
     * <p>计数口径是"半径内消失了几扇门"而不是"删了几条记录"：双向门删两条记录但只算一扇门，
     * 否则玩家看到的数字会是实际门数的两倍。
     */
    public static int clear(ServerPlayer player, double radius) {
        PortalLinkManager links = AeroPortals.links();
        if (player == null || links == null) {
            return 0;
        }
        List<PortalTargeting.Gate> gates = PortalTargeting.gates(links.all(), links.frameProvider());
        Vector3d center = new Vector3d(player.getX(), player.getY(), player.getZ());
        List<PortalTargeting.Gate> matches =
                PortalTargeting.withinRadius(gates, player.level().dimension(), center, radius);
        if (matches.isEmpty()) {
            return 0;
        }
        List<UUID> linkIds = new ArrayList<>();
        for (PortalTargeting.Gate gate : matches) {
            linkIds.add(gate.linkId());
        }
        List<UUID> ids = expandToPairs(linkIds, links.all());
        apply(player.server, links, ids, false, true);
        return matches.size();
    }

    /**
     * 方块被破坏时的联动注销：凡是门面矩形覆盖到这一格的门，整组删除。
     *
     * <p>为什么整组而不是单侧：方块没了，那扇门的"实体门框"也就不存在了，
     * 只删一侧会留下一条通往空气的单向通道。玩家拆门框的意图是"这扇门没了"。
     *
     * @return 被清除的物理门数量
     */
    public static int removeTouching(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel serverLevel) || pos == null) {
            return 0;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        ResourceKey<Level> dimension = serverLevel.dimension();
        List<PortalTargeting.Gate> gates = PortalTargeting.gates(links.all(), links.frameProvider());
        List<UUID> linkIds = new ArrayList<>();
        for (PortalTargeting.Gate gate : gates) {
            if (gate.dimension().equals(dimension)
                    && PortalTargeting.touchesBlock(gate, pos, PortalTargeting.BLOCK_MARGIN)) {
                linkIds.add(gate.linkId());
            }
        }
        if (linkIds.isEmpty()) {
            return 0;
        }
        List<UUID> ids = expandToPairs(linkIds, links.all());
        apply(serverLevel.getServer(), links, ids, false, true);
        return linkIds.size();
    }

    /** Handle replacement/explosions and ship-local breaks. Compare in storage coordinates,
     * never against a moving ship's world AABB. Assembly may move the frame into a Sable plot. */
    public static void frameRemoved(ServerLevel level, BlockPos pos) {
        var manager = AeroPortals.links();
        if (manager == null) return;
        var ids = new ArrayList<UUID>();
        for (var link : manager.all()) {
            if ((link.dimA().equals(level.dimension()) && onRim(link.a(), pos))
                    || (link.dimB().equals(level.dimension()) && onRim(link.b(), pos))) ids.add(link.id());
        }
        if (ids.isEmpty()) return;
        var server = level.getServer();
        if (!com.aeroportal.compat.SableCompat.isAvailable()) {
            apply(server, manager, expandToPairs(ids, manager.all()), false, true);
            return;
        }
        var block = pos.immutable();
        server.tell(new net.minecraft.server.TickTask(server.getTickCount() + 1, () -> {
            if (manager != AeroPortals.links() || (level.isLoaded(block)
                    && level.getBlockState(block).getBlock() instanceof com.aeroportal.block.PortalFrameBlock)) return;
            for (UUID id : ids) {
                var link = manager.get(id).orElse(null);
                if (link == null) continue;
                var end = link.dimA().equals(level.dimension()) && onRim(link.a(), block) ? link.a()
                        : link.dimB().equals(level.dimension()) && onRim(link.b(), block) ? link.b() : null;
                if (end == null) continue;
                if (com.aeroportal.compat.SableCompat.rebindToSubLevel(level, end).isPresent()) continue;
                remove(server, manager, id, true);
            }
        }));
    }

    private static boolean onRim(PortalEndpoint e, BlockPos pos) {
        Vector3d delta = new Vector3d(pos.getX()+.5, pos.getY()+.5, pos.getZ()+.5).sub(e.localOrigin());
        if (Math.abs(delta.dot(e.axisW().cross(e.axisH(), new Vector3d())) + .5) > 1e-5) return false;
        double x = delta.dot(e.axisW()) + .5, y = delta.dot(e.axisH()) + .5;
        if (x < -1e-5 || y < -1e-5 || x > e.width()+1.00001 || y > e.height()+1.00001) return false;
        return x < 1e-5 || y < 1e-5 || x > e.width()+.99999 || y > e.height()+.99999;
    }

    /** 删记录 + 释放预热票据 + 停视区推送 + 广播移除包。 */
    private static Outcome apply(MinecraftServer server, PortalLinkManager links, List<UUID> ids,
                                 boolean unboundCounterpart, boolean cascade) {
        if (ids.isEmpty()) {
            return NOTHING;
        }
        // removeLinks 已经释放了预热票据并广播过一次全量门列表；这里只补"停推送 + 客户端清理"两件事。
        int removed = links.removeLinks(ids);
        if (removed <= 0) {
            return NOTHING;
        }
        for (UUID id : ids) {
            PortalViewStreamer.releasePortal(id);
        }
        AeroPortalsNetwork.broadcastRemoval(server, ids);
        AeroPortals.LOGGER.info("{} removed {} portal link(s) {} (cascade={}, unboundCounterpart={})",
                AeroPortals.MODID, removed, ids, cascade, unboundCounterpart);
        return new Outcome(List.copyOf(ids), unboundCounterpart);
    }
}
