package games.qore.foreman.client.mc.mixin.flashback;

import com.moulberry.flashback.playback.ReplayConfigurationPacketHandler;
import games.qore.foreman.client.mc.FlashbackLook;
import net.minecraft.network.protocol.common.ClientboundPostEffectsPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** The post effects a replay's configuration packets set, as {@link ReplayGamePacketHandlerMixin}. */
@Mixin(value = ReplayConfigurationPacketHandler.class, remap = false)
public class ReplayConfigurationPacketHandlerMixin {
    @Inject(method = "handlePostEffects", at = @At("HEAD"))
    private void foreman$postEffects(ClientboundPostEffectsPacket packet, CallbackInfo ci) {
        FlashbackLook.INSTANCE.setRecorded(List.copyOf(packet.postEffects()));
    }
}
