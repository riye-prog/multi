package multi.mixin;

import multi.Multi;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Inject(method = "update", at = @At("TAIL"))
	private void multi$frame(DeltaTracker deltaTracker, CallbackInfo ci) {
		if (Multi.queue != null) Multi.queue.frame();
	}
}
