package multi.mixin;

import java.util.Arrays;
import multi.Multi;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Options.class)
public abstract class OptionsMixin {
	@Shadow
	@Final
	@Mutable
	public KeyMapping[] keyMappings;

	@Inject(method = "load", at = @At("HEAD"))
	private void multi$keys(CallbackInfo ci) {
		KeyMapping[] added = Multi.createKeys();
		for (KeyMapping existing : this.keyMappings) {
			if (existing == added[0]) return;
		}
		KeyMapping[] all = Arrays.copyOf(this.keyMappings, this.keyMappings.length + added.length);
		System.arraycopy(added, 0, all, this.keyMappings.length, added.length);
		this.keyMappings = all;
	}
}
