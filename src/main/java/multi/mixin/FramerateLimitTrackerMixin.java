package multi.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import multi.WallScreen;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
	@Shadow
	@Final
	private Minecraft minecraft;

	@Inject(method = "getFramerateLimit", at = @At("RETURN"), cancellable = true)
	private void multi$wall(CallbackInfoReturnable<Integer> cir) {
		if (cir.getReturnValue() == 60 && this.minecraft.gui.screen() instanceof WallScreen) cir.setReturnValue(120);
	}
}
