package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 跨门碰撞投影的"门从哪来"：服务端读 {@link AeroPortals#links()}，客户端读同步缓存。
 *
 * <p>为什么要这一层间接：{@code ClientPortalCache} 在 {@code client} 包里，通用代码（mixin）
 * 直接引用它会在专用服务器上触发客户端类加载。这里用可注册的 supplier，客户端在自己的
 * 静态初始化里登记，服务端那条路径永远不会碰到客户端类。
 */
public final class CrossPortalCollisionSources {

    /** 只认世界坐标系（Sable 子层级需要真实姿态，投影暂不覆盖）。 */
    public static final PortalFrameProvider IDENTITY = space ->
            space instanceof FrameSpace.World ? Optional.of(Pose.IDENTITY) : Optional.empty();

    private static volatile Supplier<List<PortalLink>> clientLinks = List::of;
    private static volatile PortalFrameProvider clientProvider = IDENTITY;

    private CrossPortalCollisionSources() {
    }

    public static void setClient(Supplier<List<PortalLink>> links, PortalFrameProvider provider) {
        if (links != null) {
            clientLinks = links;
        }
        if (provider != null) {
            clientProvider = provider;
        }
    }

    /**
     * 热路径用：返回<b>实时视图，不做拷贝</b>。
     *
     * <p>碰撞查询在每个实体每次 {@code Entity#collide} 都会调它；原先的
     * {@code List.copyOf(manager.all())} 会在这里每帧分配一个新列表，是纯浪费。
     * 服务端与客户端都在各自的主线程上读写门表，遍历期间不会被并发改动。
     */
    public static Collection<PortalLink> linkView(boolean clientSide) {
        if (clientSide) {
            return clientLinks.get();
        }
        PortalLinkManager manager = AeroPortals.links();
        return manager == null ? List.of() : manager.all();
    }

    /** 需要快照的调用方（诊断、测试）用这个：拷贝一份，避免遍历期间被改动。 */
    public static List<PortalLink> links(boolean clientSide) {
        return List.copyOf(linkView(clientSide));
    }

    public static PortalFrameProvider provider(boolean clientSide) {
        if (clientSide) {
            return clientProvider;
        }
        PortalLinkManager manager = AeroPortals.links();
        return manager == null ? IDENTITY : manager.frameProvider();
    }
}
