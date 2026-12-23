package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.CreateCompat;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Create Mixin 配置的开关：Create 不在场时整份 {@code create.mixins.json} 一条都不应用。
 *
 * <p><b>为什么用资源探测而不是 {@code ModList}：</b>Mixin 插件在 mod 加载之前就会被实例化，
 * 那时 {@code ModList} 还不存在；而 {@code Class.forName} 又有可能过早触发 Create 的类初始化。
 * 直接看类文件在不在 classpath 上，是唯一既安全又早的手段。
 *
 * <p><b>为什么在这里 install：</b>这是「Create 确实在场」的第一个确定时刻，
 * 且此时创建 {@link CreateBridge} 是安全的——不存在 Create 时这行根本不会执行。
 */
public final class CreateMixinPlugin implements IMixinConfigPlugin {

    private static boolean createPresent;
    private boolean liftCamera;

    /** 供 {@code CreateBridge} 之外的地方判断（目前只有日志用）。 */
    static boolean createPresent() {
        return createPresent;
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("aeroportal/create");

    @Override
    public void onLoad(String mixinPackage) {
        ClassLoader loader = CreateMixinPlugin.class.getClassLoader();
        boolean byResource = loader.getResource("com/simibubi/create/Create.class") != null;
        boolean byLoadingModList = false;
        try {
            net.neoforged.fml.loading.LoadingModList loadingModList =
                    net.neoforged.fml.loading.FMLLoader.getLoadingModList();
            byLoadingModList = loadingModList != null && loadingModList.getModFileById("create") != null;
        } catch (Throwable ignored) {
            // Early Mixin initialization can precede FML's mod scan; keep the other probes as fallbacks.
        }
        boolean byModList = false;
        try {
            byModList = net.neoforged.fml.ModList.get() != null && net.neoforged.fml.ModList.get().isLoaded("create");
        } catch (Throwable ignored) {
            // ModList 在 mixin 插件阶段通常还不存在，这里只是兜底探测
        }
        createPresent = byLoadingModList || byResource || byModList;
        LOG.info("[aeroportal] create mixin gate: loadingModList={} resource={} modlist={} present={}",
                byLoadingModList, byResource, byModList, createPresent);
        if (createPresent) {
            CreateCompat.install(new CreateBridge());
            LOG.info("[aeroportal] Create kinetic bridge active");
            if (net.neoforged.fml.loading.FMLLoader.getDist() == net.neoforged.api.distmarker.Dist.CLIENT) {
                String create = loadedVersion("create");
                String flywheel = loadedVersion("flywheel");
                liftCamera = "6.0.10".equals(create) && "1.0.6".equals(flywheel);
                if (!liftCamera) {
                    LOG.warn("Untested Create {} / Flywheel {}. Leaving the lift camera unchanged.",
                            create, flywheel);
                }
            }
        }
    }

    private static String loadedVersion(String id) {
        var mods = net.neoforged.fml.loading.FMLLoader.getLoadingModList();
        if (mods == null) return "unknown";
        return mods.getMods().stream().filter(m -> id.equals(m.getModId()))
                .map(m -> m.getVersion().toString()).findFirst().orElse("unknown");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith(".LiftCameraMixin") || mixinClassName.endsWith(".LiftProjectionMixin")) {
            return liftCamera;
        }
        return createPresent;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
