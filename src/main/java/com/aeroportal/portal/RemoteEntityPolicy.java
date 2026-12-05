package com.aeroportal.portal;

/**
 * 远端实体（门内镜像）的三条判据：纯函数，不引用任何 {@code net.minecraft.client.*}。
 *
 * <h2>为什么单独抽出来</h2>
 * <p>这三条判据分别决定「门里画不画」「服务端发不发」「旧快照丢不丢」，每一条都直接对应一种
 * 可见故障：完美重影、幻影实体挡路、门里一只原地不动的僵尸。它们全是布尔表达式，
 * 不持有任何 Minecraft 状态——放进渲染器或服务端服务里就只能靠实机截图验证；
 * 抽成纯函数后每条判据的边界都能被单测钉住。
 *
 * <p>三条判据<b>只表达"该不该"</b>，不负责取数：调用方先拿到 id / uuid / 距离 / 时钟，
 * 再把值传进来。判据本身不访问 {@code ClientLevel}、不读网络包、不碰 GL 状态，
 * 因此在渲染线程、服务端线程、单测里都能安全调用。
 */
public final class RemoteEntityPolicy {

    private RemoteEntityPolicy() {
    }

    /**
     * 这条远端实体该不该被镜像渲染。
     *
     * <p>判据：{@code inPortalFrustum && distanceToVirtualCamera <= maxDistanceBlocks
     * && !(sameDimension && presentInLocalLevel)}。
     *
     * <h2>为什么必须先过视锥</h2>
     * <p>离屏通道只画门洞里那一片。视锥是按「虚拟相机 + 门投影」算出来的，实体 AABB 要先平移到
     * 远端坐标再判；不判的话，门洞外的实体会被画进 FBO 的边缘，合成时贴在门框外沿成为悬空残影。
     *
     * <h2>为什么还要一条距离上限</h2>
     * <p>用的是地形层同一个半径（视距减 4 个区块、下限 32 格，见
     * {@code RemoteTerrainRenderer#remoteReachBlocks}）。两者必须一致：地形层没画那片方块，
     * 实体却照画，就会看到一只站在虚空里的僵尸。距离取到<b>虚拟相机</b>的欧氏距离——
     * 门里的画面是虚拟相机看到的画面，不是主相机看到的。
     *
     * <h2>去重：{@code !(sameDimension && presentInLocalLevel)} 是唯一来源</h2>
     * <p>同维度时，门对侧的区块往往<b>就在本地</b> {@code ClientLevel} 里（中近距离门对尤其如此，
     * 只是落在主相机 ViewArea 之外）。原版实体循环
     * （{@code LevelRenderer#renderLevel} 里的 {@code entitiesForRendering()}）在离屏通道里
     * 已经把它画过一遍了——同一个实体对象、同一个虚拟相机、同一套 view/projection，
     * 再画一次得到的不是"稍微错位的重影"，而是<b>像素级完全重合的两次绘制</b>：
     * 半透明层（史莱姆、光灵箭、附魔光效）会明显加深，深度测试下还会出现闪烁。
     *
     * <p>跨维度时本地实体表里<b>不可能</b>有它（客户端只有一个 {@code ClientLevel}），
     * 所以只在 {@code sameDimension} 时查本地，跨维度一律不查——否则一个和本地某实体撞号的
     * 远端实体会被无辜跳过。
     *
     * <p><b>为什么只能在渲染前判：</b>原版渲染循环不回报"画了哪些实体"，
     * {@code LevelRenderer} 只累加一个 {@code renderedEntities} 计数，不记录 id 集合；
     * 渲染之后再想排除已经画过的实体，只能靠像素或深度回读，既昂贵又不可靠。
     * 所以判据必须在 {@code dispatcher.render} 之前用服务端 id / uuid 完成。
     *
     * @param sameDimension        这条远端实体所属维度是否就是玩家当前所在维度
     * @param presentInLocalLevel  同维度前提下，本地 {@code ClientLevel} 是否已有同 id 或同 uuid 的实体
     * @param inPortalFrustum      实体 AABB（平移到远端坐标后）是否落在虚拟相机视锥内
     * @param distanceToVirtualCamera 实体到虚拟相机（不是主相机）的距离，格
     * @param maxDistanceBlocks    距离上限，与地形层共用同一半径
     * @return 是否应该画；距离为 {@code NaN} 时返回 {@code false}（无法证明在范围内就不画）
     */
    public static boolean shouldDrawMirror(boolean sameDimension, boolean presentInLocalLevel,
                                           boolean inPortalFrustum, double distanceToVirtualCamera,
                                           double maxDistanceBlocks) {
        if (!inPortalFrustum) {
            return false;
        }
        if (sameDimension && presentInLocalLevel) {
            return false;
        }
        if (Double.isNaN(distanceToVirtualCamera)) {
            return false;
        }
        return distanceToVirtualCamera <= maxDistanceBlocks;
    }

    /**
     * 服务端该不该给这个订阅者发这个实体。
     *
     * <p>判据：{@code !isRemoved && !isSpectator && !isInvisible && !isSelf
     * && distanceToPortalCenter <= maxDistanceBlocks}。
     *
     * <h2>每一条挡的是什么</h2>
     * <ul>
     *   <li>{@code isRemoved}：实体已经死了/被卸载，再发就是一条永远收不到 remove 的幽灵。</li>
     *   <li>{@code isSpectator}：旁观者模式下的玩家不该出现在门内镜像里——他自己都穿不过方块。</li>
     *   <li>{@code isInvisible}：原版客户端对隐身实体本来就不画，发过去只会让门里多出一个
     *       "看不见但占着位置"的东西（名牌、影子、碰撞错觉），纯粹浪费带宽。</li>
     *   <li>{@code isSelf}：订阅者自己的镜像永远不该出现。第三人称下门里会多出"另一个我"，
     *       而且它会跟着本地预测一起抖，看起来像分身。</li>
     *   <li>距离上限：与渲染侧同一个半径。发得比画得远，就是每 tick 白白编码、解码、维护快照。</li>
     * </ul>
     *
     * <p>距离量的是<b>实体到门中心</b>，不是到玩家：订阅的是"门洞里能看到的那片区域"，
     * 玩家退到 30 格外观望时，门里的画面依然是门口那一圈。
     *
     * @param isSpectator           实体是否处于旁观者模式
     * @param isInvisible           实体是否隐身
     * @param isRemoved             实体是否已被移除
     * @param isSelf                这个实体是不是订阅者本人
     * @param distanceToPortalCenter 实体到（目标侧）门中心的距离，格
     * @param maxDistanceBlocks      距离上限
     * @return 是否应该发给这个订阅者；距离为 {@code NaN} 时不发
     */
    public static boolean shouldTrack(boolean isSpectator, boolean isInvisible, boolean isRemoved,
                                      boolean isSelf, double distanceToPortalCenter,
                                      double maxDistanceBlocks) {
        if (isRemoved || isSpectator || isInvisible || isSelf) {
            return false;
        }
        if (Double.isNaN(distanceToPortalCenter)) {
            return false;
        }
        return distanceToPortalCenter <= maxDistanceBlocks;
    }

    /**
     * 快照是否已经过期（服务端漏发 remove 时的兜底）。
     *
     * <p>判据：{@code lastUpdateTick <= 0 → 过期}，否则 {@code nowTick - lastUpdateTick > timeoutTicks}。
     *
     * <h2>为什么需要这条兜底</h2>
     * <p>远端快照的生命周期全靠服务端主动发 remove。实体被卸载、区块不再被追踪、连接抖动一下，
     * 任何一环漏掉，客户端就会把最后一份位置永远留在门里：一只僵尸原地不动地站着，
     * 不呼吸、不摆动，玩家走过去也碰不到它。这类"僵尸快照"是远端镜像最难在实机里归因的故障，
     * 必须在客户端自己带一个超时。
     *
     * <h2>为什么用差值而不是绝对值</h2>
     * <p>两个 tick 都是 {@code long}，直接相减在溢出回绕处仍然得到正确的差值（补码减法天然成立），
     * 而比较绝对大小会在回绕瞬间把全部快照判成过期或全部判成新鲜。
     *
     * <h2>为什么"时钟倒退"刻意不算过期</h2>
     * <p>{@code nowTick < lastUpdateTick} 会得到负差，这里按<b>未过期</b>处理。
     * 服务端 {@code gameTime} 与客户端 {@code gameTime} 允许有若干 tick 的偏差
     * （客户端时间由 {@code ClientboundSetTimePacket} 同步），若把负差当成过期，
     * 每一条刚到的快照都会在到达的那一帧被判死，表现为门内实体疯狂闪烁。
     *
     * <p>{@code lastUpdateTick <= 0} 视为"从未更新过"，立即过期：0 是"没有时间戳"的哨兵值，
     * 一个没有时间戳的快照无法证明自己新鲜，只能靠下一帧的完整快照重建。
     *
     * @param lastUpdateTick 快照最后一次更新的 tick（非正数表示没有时间戳）
     * @param nowTick        当前 tick
     * @param timeoutTicks   容忍的静默 tick 数；非正数表示"下一个 tick 就算过期"
     * @return 是否已过期
     */
    public static boolean isStale(long lastUpdateTick, long nowTick, int timeoutTicks) {
        if (lastUpdateTick <= 0L) {
            return true;
        }
        return nowTick - lastUpdateTick > (long) timeoutTicks;
    }
}
