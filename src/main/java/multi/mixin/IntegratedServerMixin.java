package multi.mixin;

import java.util.function.BooleanSupplier;
import multi.Multi;
import multi.QueuedWorld;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
	@Inject(method = "tickServer", at = @At("HEAD"))
	private void multi$tick(BooleanSupplier haveTime, CallbackInfo ci) {
		if (Multi.queue == null) return;
		IntegratedServer self = (IntegratedServer) (Object) this;
		QueuedWorld world = Multi.queue.find(self);
		if (world != null) world.serverTick(self);
	}
}
