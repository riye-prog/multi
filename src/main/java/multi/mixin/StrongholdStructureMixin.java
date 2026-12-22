package multi.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(StrongholdStructure.class)
public abstract class StrongholdStructureMixin {
	@WrapMethod(method = "generatePieces")
	private static void multi$serialize(StructurePiecesBuilder builder, Structure.GenerationContext context, Operation<Void> original) {
		synchronized (StrongholdPieces.class) {
			original.call(builder, context);
		}
	}
}
