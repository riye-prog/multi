package multi.mixin;

import java.util.concurrent.CompletableFuture;
import multi.Multi;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerSpawnFinder.class)
public abstract class PlayerSpawnFinderMixin {
	@Inject(method = "findSpawn", at = @At("HEAD"), cancellable = true)
	private static void multi$spawn(ServerLevel level, BlockPos suggestion, CallbackInfoReturnable<CompletableFuture<Vec3>> cir) {
		if (Multi.queue == null) return;
		Vec3 chosen = Multi.queue.takeSpawn(level.getServer());
		if (chosen != null) cir.setReturnValue(CompletableFuture.completedFuture(chosen));
	}
}
