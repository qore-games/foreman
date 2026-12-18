package games.qore.foreman.client.mc.mixin.flashback;

import com.moulberry.flashback.io.ReplayReader;
import com.moulberry.flashback.playback.ReplayServer;
import games.qore.foreman.client.mc.FlashbackLook;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * A snapshot played (a replay opening, a seek back, the next chunk) starts from no post effects: the snapshot sets the
 * ones of its time (replays recorded with {@link RecorderMixin}), else the packets after it do.
 */
@Mixin(value = ReplayReader.class, remap = false)
public class ReplayReaderMixin {
    @Inject(method = "handleSnapshot", at = @At("HEAD"))
    private void foreman$postEffects(ReplayServer server, CallbackInfo ci) {
        FlashbackLook.INSTANCE.setRecorded(List.of());
    }
}
