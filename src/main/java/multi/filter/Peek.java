package multi.filter;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.RuinedPortalPiece;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

final class Peek {
	private static final MethodHandle TEMPLATE = getter(TemplateStructurePiece.class, "template");
	private static final MethodHandle SETTINGS = getter(TemplateStructurePiece.class, "placeSettings");
	private static final MethodHandle POSITION = getter(TemplateStructurePiece.class, "templatePosition");
	private static final MethodHandle PLACEMENT = getter(RuinedPortalPiece.class, "verticalPlacement");
	private static final MethodHandle SALT = method(AbstractSpreadingStructurePlacement.class, "salt");

	private static final java.lang.reflect.Constructor<net.minecraft.world.level.chunk.ChunkGeneratorStructureState> STATE = stateConstructor();

	private static java.lang.reflect.Constructor<net.minecraft.world.level.chunk.ChunkGeneratorStructureState> stateConstructor() {
		try {
			java.lang.reflect.Constructor<net.minecraft.world.level.chunk.ChunkGeneratorStructureState> constructor = net.minecraft.world.level.chunk.ChunkGeneratorStructureState.class.getDeclaredConstructor(
				net.minecraft.world.level.levelgen.RandomState.class, net.minecraft.world.level.biome.BiomeSource.class, long.class, net.minecraft.world.level.ChunkPos.class, long.class, java.util.List.class
			);
			constructor.setAccessible(true);
			return constructor;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	static net.minecraft.world.level.chunk.ChunkGeneratorStructureState bareState(net.minecraft.world.level.levelgen.RandomState state, net.minecraft.world.level.biome.BiomeSource biomes, long seed, net.minecraft.world.level.ChunkPos origin) {
		try {
			return STATE.newInstance(state, biomes, seed, origin, seed, java.util.List.of());
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private Peek() {
	}

	private static MethodHandle getter(Class<?> owner, String name) {
		try {
			Field field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return MethodHandles.lookup().unreflectGetter(field);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static MethodHandle method(Class<?> owner, String name) {
		try {
			Method method = owner.getDeclaredMethod(name);
			method.setAccessible(true);
			return MethodHandles.lookup().unreflect(method);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	static StructureTemplate template(TemplateStructurePiece piece) {
		try {
			return (StructureTemplate) TEMPLATE.invoke(piece);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	static StructurePlaceSettings settings(TemplateStructurePiece piece) {
		try {
			return (StructurePlaceSettings) SETTINGS.invoke(piece);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	static BlockPos position(TemplateStructurePiece piece) {
		try {
			return (BlockPos) POSITION.invoke(piece);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	static RuinedPortalPiece.VerticalPlacement placement(RuinedPortalPiece piece) {
		try {
			return (RuinedPortalPiece.VerticalPlacement) PLACEMENT.invoke(piece);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	static int salt(AbstractSpreadingStructurePlacement placement) {
		try {
			return (int) SALT.invoke(placement);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}
}
