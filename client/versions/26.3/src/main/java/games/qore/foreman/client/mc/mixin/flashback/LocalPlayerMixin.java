package games.qore.foreman.client.mc.mixin.flashback;

import com.moulberry.flashback.Flashback;
import games.qore.foreman.client.mc.FlashbackLook;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/** In a Flashback replay (its editor, its exports) the post effects drawn are the replay's ({@link FlashbackLook}). */
@Mixin(LocalPlayer.class)
public class LocalPlayerMixin {
    @Inject(method = "getActivePostEffects", at = @At("HEAD"), cancellable = true)
    private void foreman$replayPostEffects(CallbackInfoReturnable<List<Identifier>> cir) {
        if (Flashback.isInReplay()) cir.setReturnValue(FlashbackLook.INSTANCE.postEffects());
    }
}
