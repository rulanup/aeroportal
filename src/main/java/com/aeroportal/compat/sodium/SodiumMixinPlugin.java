package com.aeroportal.compat.sodium;

import java.util.List;
import java.util.Set;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Select targets from NeoForge metadata before requesting any renderer class. */
public final class SodiumMixinPlugin implements IMixinConfigPlugin {
    private SodiumVersion selected = SodiumVersion.ABSENT;
    private String entityCullingVersion;

    @Override
    public void onLoad(String mixinPackage) {
        if (FMLLoader.getDist() != Dist.CLIENT) return;
        var mods = FMLLoader.getLoadingModList();
        if (mods == null) return;
        String version = mods.getMods().stream().filter(m -> m.getModId().equals("sodium"))
                .map(m -> m.getVersion().toString()).findFirst().orElse(null);
        selected = SodiumVersion.detect(version);
        var logger = LoggerFactory.getLogger("aeroportal/sodium");
        if (selected == SodiumVersion.UNKNOWN) {
            logger.warn("Unsupported Sodium {}. Skipping native portal views. Tested NeoForge builds: "
                    + "0.6.13 and 0.8.12 for Minecraft 1.21.1.", version);
        } else if (selected.supported()) {
            logger.info("Sodium {}: enabling isolated portal visibility ({})", version, selected);
            entityCullingVersion = mods.getMods().stream().filter(m -> m.getModId().equals("entityculling"))
                    .map(m -> m.getVersion().toString()).findFirst().orElse(null);
            if (entityCullingVersion != null) {
                if (selected.applies("EntityCullingViewMixin", entityCullingVersion)) {
                    logger.info("EntityCulling {}: isolating main-camera occlusion inside portal views",
                            entityCullingVersion);
                } else {
                    logger.warn("Untested EntityCulling {}. Its main-camera mask may hide entities through portals.",
                            entityCullingVersion);
                }
            }
        }
        SodiumCompat.select(selected);
    }

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        return selected.applies(mixin.substring(mixin.lastIndexOf('.') + 1), entityCullingVersion);
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> targets, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String name, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String name, IMixinInfo info) {}
}
