package games.qore.foreman.client.mc.mixin.flashback;

import games.qore.foreman.client.mc.Mc;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * foreman-mc.mixins.json's plugin: the mixins of this package, which reach into Flashback's classes (or only matter in
 * its replays), are added only when the Flashback release the layer is built against ({@link Mc#FLASHBACK}) is installed.
 */
public class FlashbackMixins implements IMixinConfigPlugin {
    private static final List<String> MIXINS = List.of(
        "flashback.RecorderMixin",
        "flashback.ReplayGamePacketHandlerMixin",
        "flashback.ReplayConfigurationPacketHandlerMixin",
        "flashback.ReplayReaderMixin",
        "flashback.LocalPlayerMixin",
        "flashback.GlowMixin"
    );

    @Override
    public List<String> getMixins() {
        var flashback = FabricLoader.getInstance().getModContainer("flashback");
        if (flashback.isEmpty() || !flashback.get().getMetadata().getVersion().getFriendlyString().equals(Mc.FLASHBACK)) return null;
        return MIXINS;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
