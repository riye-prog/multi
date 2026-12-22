package seedfinder;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;

public enum SpawnType {
	VILLAGE("villages", "village_plains", "village_desert", "village_savanna", "village_snowy", "village_taiga"),
	RUINED_PORTAL(
		"ruined_portals", "ruined_portal", "ruined_portal_desert", "ruined_portal_jungle", "ruined_portal_swamp", "ruined_portal_mountain", "ruined_portal_ocean"
	),
	SHIPWRECK("shipwrecks", "shipwreck", "shipwreck_beached"),
	BEACHED_SHIPWRECK("shipwrecks", "shipwreck_beached"),
	DESERT_TEMPLE("desert_pyramids", "desert_pyramid"),
	JUNGLE_TEMPLE("jungle_temples", "jungle_pyramid"),
	BURIED_TREASURE("buried_treasures", "buried_treasure");

	public final ResourceKey<StructureSet> set;
	public final Set<ResourceKey<Structure>> structures;

	SpawnType(String set, String... structures) {
		this.set = ResourceKey.create(Registries.STRUCTURE_SET, Identifier.withDefaultNamespace(set));
		this.structures = Stream.of(structures).map(s -> ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace(s))).collect(Collectors.toUnmodifiableSet());
	}

	public String id() {
		return this.name().toLowerCase(Locale.ROOT);
	}

	public static SpawnType byId(String id) {
		for (SpawnType type : values()) {
			if (type.id().equals(id)) return type;
		}
		return null;
	}
}
