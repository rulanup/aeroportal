package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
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

    public static List<PortalLink> links(boolean clientSide) {
        if (clientSide) {
            return clientLinks.get();
        }
        PortalLinkManager manager = AeroPortals.links();
        return manager == null ? List.of() : List.copyOf(manager.all());
    }

    public static PortalFrameProvider provider(boolean clientSide) {
        if (clientSide) {
            return clientProvider;
        }
        PortalLinkManager manager = AeroPortals.links();
        return manager == null ? IDENTITY : manager.frameProvider();
    }
}
