package com.aeroportal.compat.iris;

import com.aeroportal.compat.sodium.SodiumVersion;
import java.util.List;
import java.util.Set;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Keep the entire Iris ABI out of the server and the vanilla client class graph. */
public final class IrisMixinPlugin implements IMixinConfigPlugin {
    @Override public void onLoad(String pkg) {
        if (FMLLoader.getDist() != Dist.CLIENT || FMLLoader.getLoadingModList() == null) return;
        FMLLoader.getLoadingModList().getMods().stream().filter(m -> m.getModId().equals("iris"))
                .findFirst().ifPresent(m -> {
                    String version = m.getVersion().toString();
                    IrisVersion.installed = true;
                    var sodium = FMLLoader.getLoadingModList().getMods().stream()
                            .filter(mod -> mod.getModId().equals("sodium"))
                            .map(mod -> SodiumVersion.detect(mod.getVersion().toString()))
                            .findFirst().orElse(SodiumVersion.ABSENT);
                    IrisVersion.supported = IrisVersion.matches(version) && sodium == SodiumVersion.MODERN;
                    var log = LoggerFactory.getLogger("aeroportal/iris");
                    if (IrisVersion.supported) log.info("Iris {}: isolated portal passes enabled", version);
                    else log.warn("Untested Iris {} / Sodium {}. Skipping version-specific portal shader hooks", version, sodium);
                });
    }
    @Override public boolean shouldApplyMixin(String target, String name) { return IrisVersion.supported; }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> targets, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String name, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String name, IMixinInfo info) {}
}
