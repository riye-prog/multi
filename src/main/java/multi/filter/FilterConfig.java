package multi.filter;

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
import multi.Multi;
import net.minecraft.resources.Identifier;

public final class FilterConfig {
	public static final List<String> BASTION_TYPES = List.of("housing", "stables", "treasure", "bridge");

	public boolean enabled = false;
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
	public int threads = 3;

	private static final Map<SpawnType, String> DEFAULT_ITEMS = Map.of(
		SpawnType.VILLAGE, "iron_ingot:3",
		SpawnType.RUINED_PORTAL, "",
		SpawnType.SHIPWRECK, "iron_ingot:3",
		SpawnType.BEACHED_SHIPWRECK, "iron_ingot:3",
		SpawnType.DESERT_TEMPLE, "",
		SpawnType.JUNGLE_TEMPLE, "",
		SpawnType.BURIED_TREASURE, "iron_ingot:3"
	);

	public static FilterConfig load(Path path) {
		FilterConfig c = new FilterConfig();
		Properties p = new Properties();
		if (Files.exists(path)) {
			try (InputStream in = Files.newInputStream(path)) {
				p.load(in);
			} catch (Exception e) {
				Multi.LOG.warn("multi: could not read {}", path, e);
			}
		}
		c.enabled = bool(p, "enabled", c.enabled);
		List<SpawnType> spawns = new ArrayList<>();
		for (String part : list(p.getProperty("spawn", "village,ruined_portal"))) {
			SpawnType type = SpawnType.byId(part);
			if (type == null) Multi.LOG.warn("multi: unknown spawn type '{}' in {}", part, path);
			else if (!spawns.contains(type)) spawns.add(type);
		}
		c.spawns = List.copyOf(spawns);
		c.spawnDistance = clamp(integer(p, "spawn_distance", c.spawnDistance), 16, 512);
		c.blacksmith = bool(p, "village_blacksmith", c.blacksmith);
		c.abandonedVillages = bool(p, "village_allow_abandoned", c.abandonedVillages);
		c.portalCompletable = bool(p, "portal_completable", c.portalCompletable);
		c.portalLighter = bool(p, "portal_lighter", c.portalLighter);
		c.portalBuried = bool(p, "portal_allow_buried", c.portalBuried);
		for (SpawnType type : SpawnType.values()) {
			c.items.put(type, items(p.getProperty(type.id() + "_items", DEFAULT_ITEMS.get(type)), path));
		}
		c.nether = bool(p, "nether", c.nether);
		c.bastionDistance = clamp(integer(p, "bastion_distance", c.bastionDistance), 0, 1024);
		c.fortressDistance = clamp(integer(p, "fortress_distance", c.fortressDistance), 0, 1024);
		Set<String> types = new LinkedHashSet<>();
		for (String part : list(p.getProperty("bastion_types", String.join(",", BASTION_TYPES)))) {
			if (BASTION_TYPES.contains(part)) types.add(part);
			else Multi.LOG.warn("multi: unknown bastion type '{}' in {}", part, path);
		}
		c.bastionTypes = types;
		Set<Identifier> avoid = new LinkedHashSet<>();
		for (String part : list(p.getProperty("nether_avoid_biomes", "basalt_deltas"))) {
			Identifier id = Identifier.tryParse(part);
			if (id != null) avoid.add(id);
		}
		c.avoidBiomes = avoid;
		c.threads = clamp(integer(p, "threads", c.threads), 1, 8);
		c.save(path);
		return c;
	}

	private void save(Path path) {
		Map<String, String> out = new LinkedHashMap<>();
		out.put("enabled", Boolean.toString(this.enabled));
		out.put("spawn", this.spawns.stream().map(SpawnType::id).collect(Collectors.joining(",")));
		out.put("spawn_distance", Integer.toString(this.spawnDistance));
		out.put("village_blacksmith", Boolean.toString(this.blacksmith));
		out.put("village_allow_abandoned", Boolean.toString(this.abandonedVillages));
		out.put("portal_completable", Boolean.toString(this.portalCompletable));
		out.put("portal_lighter", Boolean.toString(this.portalLighter));
		out.put("portal_allow_buried", Boolean.toString(this.portalBuried));
		for (SpawnType type : SpawnType.values()) {
			out.put(type.id() + "_items", this.items.get(type).entrySet().stream().map(e -> shortId(e.getKey()) + ":" + e.getValue()).collect(Collectors.joining(",")));
		}
		out.put("nether", Boolean.toString(this.nether));
		out.put("bastion_distance", Integer.toString(this.bastionDistance));
		out.put("fortress_distance", Integer.toString(this.fortressDistance));
		out.put("bastion_types", String.join(",", this.bastionTypes));
		out.put("nether_avoid_biomes", this.avoidBiomes.stream().map(FilterConfig::shortId).collect(Collectors.joining(",")));
		out.put("threads", Integer.toString(this.threads));
		StringBuilder text = new StringBuilder();
		out.forEach((k, v) -> text.append(k).append('=').append(v).append('\n'));
		try {
			Files.createDirectories(path.getParent());
			Files.writeString(path, text);
		} catch (Exception e) {
			Multi.LOG.warn("multi: could not write {}", path, e);
		}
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
			if (id == null || count < 1) Multi.LOG.warn("multi: bad item '{}' in {}", part, path);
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
		return value == null ? fallback : Boolean.parseBoolean(value.trim());
	}

	private static int integer(Properties p, String key, int fallback) {
		try {
			return Integer.parseInt(p.getProperty(key, Integer.toString(fallback)).trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}
}
