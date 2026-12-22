package multi.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import multi.filter.FortressLock;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(NetherFortressStructure.class)
public abstract class NetherFortressStructureMixin {
	@WrapMethod(method = "generatePieces")
	private static void multi$oneAtATime(StructurePiecesBuilder builder, Structure.GenerationContext context, Operation<Void> original) {
		synchronized (FortressLock.LOCK) {
			original.call(builder, context);
		}
	}
}
