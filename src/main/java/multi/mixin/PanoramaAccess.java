package multi.mixin;

import net.minecraft.client.renderer.Panorama;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Panorama.class)
public interface PanoramaAccess {
	@Accessor("spin")
	float multi$spin();
}
