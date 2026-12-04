package com.aeroportal.client;

import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * 造一个「远端方块视图」，供准星拾取（{@link CrossPortalPick}）与远端选框渲染
 * （{@link CrossPortalHighlightRenderer}）共用。
 *
 * <h2>为什么必须是一个工厂，而不是各自 {@code new}</h2>
 * <p>两条链路必须看到<b>同一份</b>方块数据。若拾取按"远端缓存"判定、渲染按"本地已加载区块"画轮廓，
 * 就会出现"准星指向 A 方块、选框却画在 B 方块上"——而且两边各自都自洽，日志里查不出谁错了。
 * 视图的构造规则集中在这里，分歧就只有一处可能。
 *
 * <h2>三种数据来源与优先级</h2>
 * <ol>
 *   <li><b>目标维度 == 玩家所在维度</b>：直接用真实 {@link Level}（{@link RemoteBlockView} 里
 *       {@code local} 分支）。中近距离门对的出口区块往往<b>已经在本地</b>，只是落在主相机
 *       ViewArea 之外画不出来；这种区块读真实世界最准（方块状态与光照都是最新的），
 *       不必干等网络包。</li>
 *   <li><b>跨维度且已收到服务端下发的 {@link RemoteDimensionState}</b>：用该状态给出的
 *       构建高度与共享注册表，否则远端区块的高度范围与生物群系染色都会错。</li>
 *   <li><b>连维度状态都还没到</b>：退回主世界默认高度（{@link #FALLBACK_MIN_Y}..
 *       {@link #FALLBACK_MAX_Y}）。宁可高度范围猜错，也不要因为一个还在路上的包让准星彻底失效。</li>
 * </ol>
 *
 * <p>包私有：返回类型 {@link RemoteBlockView} 本身就是包私有的，暴露出去也无法被其它包使用。
 */
final class RemoteViewFactory {

    /** 主世界 1.21 的构建高度下界：拿不到维度状态时的兜底。 */
    static final int FALLBACK_MIN_Y = -64;

    /** 主世界 1.21 的构建高度上界（不含）：拿不到维度状态时的兜底。 */
    static final int FALLBACK_MAX_Y = 320;

    private RemoteViewFactory() {
    }

    /**
     * 为 {@code dimension} 造一个只读方块视图。
     *
     * <p>每次调用都会对远端缓存做一次 {@code snapshot}（一次 HashMap 浅拷贝）。调用频率是
     * "每 tick 一次拾取 + 每帧一次轮廓形状查询"，拷贝量可忽略；用快照换掉缓存里的并发写，
     * 是因为渲染线程不该被网络线程的区块写入挡住。
     */
    static RemoteBlockView create(ResourceKey<Level> dimension) {
        if (dimension == null) {
            return new RemoteBlockView(Map.of(), FALLBACK_MIN_Y, FALLBACK_MAX_Y);
        }
        Map<Long, RemoteChunkData> chunks = RemoteChunkStorage.snapshot(dimension);
        Minecraft minecraft = Minecraft.getInstance();
        Level local = minecraft == null ? null : minecraft.level;
        if (local != null && dimension.equals(local.dimension())) {
            return new RemoteBlockView(chunks, local, local.getMinBuildHeight(), local.getMaxBuildHeight());
        }
        RemoteDimensionState state = RemoteDimensionStateCache.get(dimension);
        if (state == null) {
            return new RemoteBlockView(chunks, FALLBACK_MIN_Y, FALLBACK_MAX_Y);
        }
        if (local == null) {
            // 还没进世界（没有注册表可用）：至少把高度范围用对，别把 -64..320 套到洞穴维度上。
            return new RemoteBlockView(chunks, state.minBuildHeight(),
                    state.minBuildHeight() + state.height());
        }
        return new RemoteBlockView(chunks, local.registryAccess(), state);
    }
}
