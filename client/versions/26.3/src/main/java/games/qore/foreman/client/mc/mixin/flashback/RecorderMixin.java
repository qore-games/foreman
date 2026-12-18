package games.qore.foreman.client.mc.mixin.flashback;

import com.moulberry.flashback.record.Recorder;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundPostEffectsPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Consumer;

/**
 * Every snapshot of a recording (its start, each new chunk of it) holds the post effects the client has then: the server
 * sent them before, and a seek plays the snapshot, not the packet.
 */
@Mixin(value = Recorder.class, remap = false)
public class RecorderMixin {
    @Inject(method = "writeCustomSnapshot", at = @At("HEAD"))
    private void foreman$postEffects(Consumer<Packet<? super ClientGamePacketListener>> packets, CallbackInfo ci) {
        var player = Minecraft.getInstance().player;
        if (player != null) packets.accept(new ClientboundPostEffectsPacket(List.copyOf(player.getActivePostEffects())));
    }
}
