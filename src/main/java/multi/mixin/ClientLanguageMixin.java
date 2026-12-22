package multi.mixin;

import multi.Multi;
import net.minecraft.client.resources.language.ClientLanguage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientLanguage.class)
public abstract class ClientLanguageMixin {
	@Inject(method = "getOrDefault", at = @At("HEAD"), cancellable = true)
	private void multi$get(String key, String fallback, CallbackInfoReturnable<String> cir) {
		String value = Multi.translate(key);
		if (value != null) cir.setReturnValue(value);
	}

	@Inject(method = "has", at = @At("HEAD"), cancellable = true)
	private void multi$has(String key, CallbackInfoReturnable<Boolean> cir) {
		if (Multi.translate(key) != null) cir.setReturnValue(true);
	}
}
