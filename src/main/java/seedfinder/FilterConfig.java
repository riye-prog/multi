package seedfinder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.resources.Identifier;

public final class FilterConfig {
	public static final List<String> BASTION_TYPES = List.of("housing", "stables", "treasure", "bridge");

	public List<SpawnType> spawns = List.of(SpawnType.VILLAGE, SpawnType.RUINED_PORTAL);
	public int spawnDistance = 128;
	public boolean blacksmith = true;
	public boolean abandonedVillages = true;
	public boolean portalCompletable = true;
	public boolean portalLighter = true;
	public boolean portalBuried = false;
	public final Map<SpawnType, Map<Identifier, Integer>> items = new EnumMap<>(SpawnType.class);
	public boolean nether = true;
	public int bastionDistance = 160;
	public int fortressDistance = 240;
	public Set<String> bastionTypes = new LinkedHashSet<>(BASTION_TYPES);
	public Set<Identifier> avoidBiomes = new LinkedHashSet<>(List.of(Identifier.withDefaultNamespace("basalt_deltas")));

	public static FilterConfig load(Path path) throws IOException {
		FilterConfig c = new FilterConfig();
		Properties p = new Properties();
		boolean fresh = !Files.exists(path);
		if (!fresh) {
			try (InputStream in = Files.newInputStream(path)) {
				p.load(in);
			}
		}
		List<SpawnType> spawns = new ArrayList<>();
		for (String part : list(p.getProperty("spawn", "village,ruined_portal"))) {
			SpawnType type = SpawnType.byId(part);
			if (type == null) throw new IllegalArgumentException("unknown spawn type '" + part + "' in " + path);
			if (!spawns.contains(type)) spawns.add(type);
		}
		c.spawns = List.copyOf(spawns);
		c.spawnDistance = clamp(integer(p, "spawn_distance", c.spawnDistance), 16, 512);
		c.blacksmith = bool(p, "village_blacksmith", c.blacksmith);
		c.abandonedVillages = bool(p, "village_allow_abandoned", c.abandonedVillages);
		c.portalCompletable = bool(p, "portal_completable", c.portalCompletable);
		c.portalLighter = bool(p, "portal_lighter", c.portalLighter);
		c.portalBuried = bool(p, "portal_allow_buried", c.portalBuried);
		for (SpawnType type : SpawnType.values()) {
			c.items.put(type, items(p.getProperty(type.id() + "_items", ""), path));
		}
		c.nether = bool(p, "nether", c.nether);
		c.bastionDistance = clamp(integer(p, "bastion_distance", c.bastionDistance), 0, 1024);
		c.fortressDistance = clamp(integer(p, "fortress_distance", c.fortressDistance), 0, 1024);
		Set<String> types = new LinkedHashSet<>();
		for (String part : list(p.getProperty("bastion_types", String.join(",", BASTION_TYPES)))) {
			if (BASTION_TYPES.contains(part)) types.add(part);
			else throw new IllegalArgumentException("unknown bastion type '" + part + "' in " + path);
		}
		c.bastionTypes = types;
		Set<Identifier> avoid = new LinkedHashSet<>();
		for (String part : list(p.getProperty("nether_avoid_biomes", "basalt_deltas"))) {
			Identifier id = Identifier.tryParse(part);
			if (id == null) throw new IllegalArgumentException("bad biome '" + part + "' in " + path);
			avoid.add(id);
		}
		c.avoidBiomes = avoid;
		if (fresh) c.save(path);
		return c;
	}

	public FilterConfig withSpawns(List<SpawnType> wanted) {
		FilterConfig c = new FilterConfig();
		c.spawns = List.copyOf(wanted);
		c.spawnDistance = this.spawnDistance;
		c.blacksmith = this.blacksmith;
		c.abandonedVillages = this.abandonedVillages;
		c.portalCompletable = this.portalCompletable;
		c.portalLighter = this.portalLighter;
		c.portalBuried = this.portalBuried;
		c.items.putAll(this.items);
		c.nether = this.nether;
		c.bastionDistance = this.bastionDistance;
		c.fortressDistance = this.fortressDistance;
		c.bastionTypes = this.bastionTypes;
		c.avoidBiomes = this.avoidBiomes;
		return c;
	}

	private void save(Path path) throws IOException {
		Map<String, String> out = new LinkedHashMap<>();
		out.put("spawn", this.spawns.stream().map(SpawnType::id).collect(Collectors.joining(",")));
		out.put("spawn_distance", Integer.toString(this.spawnDistance));
		out.put("village_blacksmith", Boolean.toString(this.blacksmith));
		out.put("village_allow_abandoned", Boolean.toString(this.abandonedVillages));
		out.put("portal_completable", Boolean.toString(this.portalCompletable));
		out.put("portal_lighter", Boolean.toString(this.portalLighter));
		out.put("portal_allow_buried", Boolean.toString(this.portalBuried));
		out.put("ruined_portal_items", this.items.get(SpawnType.RUINED_PORTAL).entrySet().stream().map(e -> shortId(e.getKey()) + ":" + e.getValue()).collect(Collectors.joining(",")));
		out.put("nether", Boolean.toString(this.nether));
		out.put("bastion_distance", Integer.toString(this.bastionDistance));
		out.put("fortress_distance", Integer.toString(this.fortressDistance));
		out.put("bastion_types", String.join(",", this.bastionTypes));
		out.put("nether_avoid_biomes", this.avoidBiomes.stream().map(FilterConfig::shortId).collect(Collectors.joining(",")));
		StringBuilder text = new StringBuilder();
		out.forEach((k, v) -> text.append(k).append('=').append(v).append('\n'));
		Files.createDirectories(path.toAbsolutePath().getParent());
		Files.writeString(path, text);
	}

	private static String shortId(Identifier id) {
		return id.getNamespace().equals("minecraft") ? id.getPath() : id.toString();
	}

	private static Map<Identifier, Integer> items(String text, Path path) {
		Map<Identifier, Integer> wanted = new LinkedHashMap<>();
		for (String part : list(text)) {
			int count = 1;
			String name = part;
			int colon = part.lastIndexOf(':');
			if (colon > 0) {
				try {
					count = Integer.parseInt(part.substring(colon + 1));
					name = part.substring(0, colon);
				} catch (NumberFormatException ignored) {
				}
			}
			Identifier id = Identifier.tryParse(name);
			if (id == null || count < 1) throw new IllegalArgumentException("bad item '" + part + "' in " + path);
			else wanted.merge(id, count, Integer::sum);
		}
		return wanted;
	}

	private static List<String> list(String text) {
		List<String> parts = new ArrayList<>();
		for (String part : text.split(",")) {
			String trimmed = part.trim().toLowerCase(Locale.ROOT);
			if (!trimmed.isEmpty()) parts.add(trimmed);
		}
		return parts;
	}

	private static boolean bool(Properties p, String key, boolean fallback) {
		String value = p.getProperty(key);
		if (value == null) return fallback;
		return switch (value.trim().toLowerCase(Locale.ROOT)) {
			case "true" -> true;
			case "false" -> false;
			default -> throw new IllegalArgumentException(key + " needs true or false, not '" + value.trim() + "'");
		};
	}

	private static int integer(Properties p, String key, int fallback) {
		String value = p.getProperty(key);
		if (value == null) return fallback;
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(key + " needs a whole number, not '" + value.trim() + "'");
		}
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}
}
