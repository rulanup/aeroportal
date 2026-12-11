package com.aeroportal.compat;

import com.aeroportal.AeroPortals;
import com.aeroportal.config.AeroPortalsConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;

/**
 * Immersive Portals（下称 IP）软依赖探测与「全权托管」开关。
 *
 * <h2>为什么探测三个 modId</h2>
 * <p>依据本地源码 {@code D:\mc-mod\ImmersivePortalsModForNeo\src\main\resources\META-INF\neoforge.mods.toml}：
 * 同一个 jar 里注册了三个 {@code [[mods]]} —— {@code immersive_portals_core}、{@code q_misc_util}、{@code imm_ptl}。
 * 只认 {@code imm_ptl} 会漏掉只装了部分模块（或被拆包）的部署；三个任一命中即视为 IP 在场。
 *
 * <h2>为什么不在 neoforge.mods.toml 里声明依赖</h2>
 * <p>声明成 mandatory 会把「没装 IP」变成启动失败；声明成 optional 也仍然要求构建期解析到 IP 的坐标，
 * 而本仓库的 CI 上没有 {@code D:\mc-mod\ImmersivePortalsModForNeo}，加 compileOnly 依赖会直接让构建挂掉。
 * 所以这里只有 {@code ModList} 的字符串探测，外加 {@link IpPortalBridge} 的反射桥，全部可降级。
 *
 * <h2>失败行为</h2>
 * <p>探测不到、注册表未就绪、FML 不存在（单元测试）一律返回 {@code false}，即「IP 不在场」，
 * 原生管线照常工作。任何异常都不允许冒泡到调用方。
 */
public final class IpCompat {

    /** IP 核心包所在的 modId（{@code qouteall.imm_ptl.core.*}）。 */
    public static final String MOD_ID_CORE = "imm_ptl";
    /** 同 jar 的聚合 modId。 */
    public static final String MOD_ID_PORTED = "immersive_portals_core";
    /** 同 jar 的依赖库 modId（{@code q_misc_util}）。 */
    public static final String MOD_ID_UTIL = "q_misc_util";

    private static final String[] MOD_IDS = {MOD_ID_CORE, MOD_ID_PORTED, MOD_ID_UTIL};

    /**
     * IP 传送门实体类型 id。
     *
     * <p>依据 {@code qouteall/imm_ptl/core/IPModMain#registerEntityTypes}：
     * {@code regFunc.accept(McHelper.newResourceLocation("immersive_portals", "portal"), Portal.ENTITY_TYPE)}。
     * 命名空间是 {@code immersive_portals} 而不是 modId {@code imm_ptl}——这两者不一致，写错就永远拿不到类型。
     */
    private static final ResourceLocation PORTAL_ENTITY_ID =
            ResourceLocation.fromNamespaceAndPath("immersive_portals", "portal");

    private static volatile boolean loadedResolved;
    private static volatile boolean loaded;

    private static volatile boolean entityTypeResolved;
    private static volatile EntityType<?> portalEntityType;

    private IpCompat() {
    }

    /** IP 是否在场（任一模块 id 命中）。结果缓存；测试可用 {@link #resetForTesting()} 清缓存。 */
    public static boolean present() {
        if (!loadedResolved) {
            resolveLoaded();
        }
        return loaded;
    }

    /**
     * 托管<b>意图</b>：IP 在场且配置开关打开。
     *
     * <p>桥接层（{@link IpPortalBridge}）用它决定要不要去创建/销毁 IP 门实体。
     * 管线守卫不要直接用这个——见 {@link #pipelineDelegated()}。
     */
    public static boolean delegating() {
        return present() && AeroPortalsConfig.ipDelegationEnabled();
    }

    /**
     * 是否停用 aeroportal 自家的渲染/预测/传送/碰撞管线。
     *
     * <p>2026-12-07 起它与 {@link #delegating()} 同义：几何桥已被删除，
     * 不再有「桥解析失败」这种中间态可降级到。保留这个名字是因为六处管线守卫都读它，
     * 且语义上它表达的是「<b>管线</b>让位」而不是「<b>意图</b>托管」——将来若要重新引入
     * 一种需要额外前置条件的托管形态，改这里一处即可。
     */
    public static boolean pipelineDelegated() {
        return delegating();
    }

    /** 目标实体是否是 IP 的传送门实体。IP 不在场时恒为 {@code false}。 */
    public static boolean isIpPortal(Entity entity) {
        if (entity == null || !present()) {
            return false;
        }
        EntityType<?> type = portalEntityType();
        return type != null && entity.getType() == type;
    }

    /** IP 传送门实体类型；拿不到（注册表未就绪 / IP 缺席）返回 {@code null}。 */
    public static EntityType<?> portalEntityType() {
        if (!entityTypeResolved) {
            resolvePortalEntityType();
        }
        return portalEntityType;
    }

    private static synchronized void resolveLoaded() {
        if (loadedResolved) {
            return;
        }
        boolean found = false;
        try {
            net.neoforged.fml.ModList modList = net.neoforged.fml.ModList.get();
            if (modList != null) {
                for (String id : MOD_IDS) {
                    if (modList.isLoaded(id)) {
                        found = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 无 FML 环境（JUnit）或 ModList 尚未初始化：按「不在场」处理。
        }
        loaded = found;
        loadedResolved = true;
        if (found) {
            logInfo("Immersive Portals detected; delegation switch = {}", AeroPortalsConfig.ipDelegationEnabled());
        }
    }

    private static synchronized void resolvePortalEntityType() {
        if (entityTypeResolved) {
            return;
        }
        EntityType<?> resolved = null;
        try {
            resolved = BuiltInRegistries.ENTITY_TYPE.getOptional(PORTAL_ENTITY_ID).orElse(null);
        } catch (Throwable ignored) {
            // 注册表未绑定（单元测试）时保持 null。
        }
        portalEntityType = resolved;
        entityTypeResolved = true;
    }

    private static void logInfo(String message, Object argument) {
        try {
            AeroPortals.LOGGER.info(message, argument);
        } catch (Throwable ignored) {
            // 日志器在极端环境下不可用时也不能让探测失败。
        }
    }

    /** 仅测试使用：清空全部缓存，让下一次探测重新执行。 */
    public static synchronized void resetForTesting() {
        loadedResolved = false;
        loaded = false;
        entityTypeResolved = false;
        portalEntityType = null;
    }
}
