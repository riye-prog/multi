package multi.filter;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;

public final class Loot {
	public static final Identifier OBSIDIAN = Identifier.withDefaultNamespace("obsidian");
	public static final Identifier FLINT_AND_STEEL = Identifier.withDefaultNamespace("flint_and_steel");
	public static final Identifier FIRE_CHARGE = Identifier.withDefaultNamespace("fire_charge");

	private static final Constructor<LootContext> CONTEXT = contextConstructor();

	private final ReloadableServerRegistries.Holder tables;
	private final ServerLevel level;

	private Loot(ReloadableServerRegistries.Holder tables, ServerLevel level) {
		this.tables = tables;
		this.level = level;
	}

	static Loot detached(ReloadableServerRegistries.Holder tables, RegistryAccess registries) {
		try {
			Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
			unsafeField.setAccessible(true);
			Object unsafe = unsafeField.get(null);
			ServerLevel level = (ServerLevel) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, ServerLevel.class);
			Field access = Level.class.getDeclaredField("registryAccess");
			access.setAccessible(true);
			access.set(level, registries);
			return new Loot(tables, level);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Constructor<LootContext> contextConstructor() {
		try {
			Constructor<LootContext> constructor = LootContext.class.getDeclaredConstructor(LootParams.class, RandomSource.class, HolderGetter.Provider.class);
			constructor.setAccessible(true);
			return constructor;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	public void roll(ResourceKey<LootTable> key, long seed, BlockPos pos, Map<Identifier, Integer> items) {
		if (seed == 0L) return;
		LootTable table = this.tables.getLootTable(key);
		LootParams params = new LootParams.Builder(this.level).withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos)).create(LootContextParamSets.CHEST);
		LootContext context;
		try {
			context = CONTEXT.newInstance(params, RandomSource.create(seed), this.tables.lookup());
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
		table.getRandomItemsRaw(context, stack -> {
			if (!stack.isEmpty()) items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()), stack.getCount(), Integer::sum);
		});
	}

	public static void roll(ServerLevel level, ResourceKey<LootTable> key, long seed, BlockPos pos, int size, Map<Identifier, Integer> items) {
		if (seed == 0L) return;
		LootTable table = level.getServer().reloadableRegistries().getLootTable(key);
		SimpleContainer inventory = new SimpleContainer(size);
		LootParams params = new LootParams.Builder(level).withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos)).create(LootContextParamSets.CHEST);
		table.fill(inventory, params, seed);
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isEmpty()) items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()), stack.getCount(), Integer::sum);
		}
	}

	public static String missing(Map<Identifier, Integer> items, Map<Identifier, Integer> wanted) {
		for (Map.Entry<Identifier, Integer> entry : wanted.entrySet()) {
			int have = items.getOrDefault(entry.getKey(), 0);
			if (have < entry.getValue()) return entry.getKey().getPath() + " " + have + "/" + entry.getValue();
		}
		return null;
	}

	public static boolean hasLighter(Map<Identifier, Integer> items) {
		return items.containsKey(FLINT_AND_STEEL) || items.containsKey(FIRE_CHARGE);
	}
}
