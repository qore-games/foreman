package games.qore.foreman.client.mc.mixin.flashback;

import com.moulberry.flashback.Flashback;
import games.qore.foreman.client.mc.FlashbackLook;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A replay set to draw no glowing outlines (flashback_visibility glow) draws none, but for entities Flashback forces to glow. */
@Mixin(Minecraft.class)
public class GlowMixin {
    @Inject(method = "shouldEntityAppearGlowing", at = @At("HEAD"), cancellable = true)
    private void foreman$replayGlow(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (Flashback.isInReplay() && !FlashbackLook.INSTANCE.glows(entity)) cir.setReturnValue(false);
    }
}
