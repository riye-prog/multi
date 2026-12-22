package multi.filter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import com.mojang.datafixers.DataFixer;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Util;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.RuinedPortalPiece;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockAgeProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PrimaryLevelData;

public final class Worldgen implements AutoCloseable {
	static final int SPAWN_SLACK = -12;
	public final java.util.concurrent.atomic.AtomicLongArray phaseNanos = new java.util.concurrent.atomic.AtomicLongArray(7);
	public final java.util.concurrent.atomic.AtomicLongArray phaseRuns = new java.util.concurrent.atomic.AtomicLongArray(7);

	long lap(int phase, long since) {
		long now = System.nanoTime();
		this.phaseNanos.addAndGet(phase, now - since);
		this.phaseRuns.incrementAndGet(phase);
		return now;
	}

	public String phases() {
		String[] names = {"noise setup", "structure setup", "spawn search", "village layouts", "nether", "other structure starts", "portal prediction"};
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < 7; i++) {
			long runs = Math.max(1, this.phaseRuns.get(i));
			out.append(i == 0 ? "" : ", ").append(names[i]).append(' ').append(this.phaseRuns.get(i)).append("x ").append(String.format("%.2f", this.phaseNanos.get(i) / 1e6 / runs)).append(" ms, total ").append(this.phaseNanos.get(i) / 1_000_000_000L).append(" s");
		}
		return out.toString();
	}

	private static final String[] FUNNEL = {"nether math", "no spawn structure", "nothing near spawn", "no biome", "too far", "portal frame", "portal buried", "portal loot", "nether", "village layout", "passed"};
	public final java.util.concurrent.atomic.AtomicLongArray funnel = new java.util.concurrent.atomic.AtomicLongArray(FUNNEL.length);

	Candidate drop(int stage) {
		this.funnel.incrementAndGet(stage);
		return null;
	}

	public String funnel() {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < FUNNEL.length; i++) out.append(i == 0 ? "" : ", ").append(FUNNEL[i]).append(' ').append(this.funnel.get(i));
		return out.toString();
	}

	public final java.util.concurrent.atomic.AtomicLongArray lootStats = new java.util.concurrent.atomic.AtomicLongArray(4);

	private final WorldStem stem;
	private final LevelStorageSource.LevelStorageAccess storage;
	final RegistryAccess.Frozen registries;
	final StructureTemplateManager templates;
	final HolderGetter<NormalNoise> noises;
	final HolderLookup<StructureSet> sets;
	final Registry<Structure> structures;
	final Dimension overworld;
	final Dimension nether;
	private final Map<Structure, int[]> decorationSlot = new HashMap<>();

	record Dimension(ResourceKey<Level> level, ChunkGenerator generator, LevelHeightAccessor height) {
	}

	public static CompletableFuture<Worldgen> load(Executor main, Path gameDirectory, DataFixer fixer) {
		PackRepository packs = ServerPacksSource.createVanillaTrustedRepository();
		LevelSettings settings = new LevelSettings(
			"multi-filter", GameType.SURVIVAL, new LevelSettings.DifficultySettings(Difficulty.EASY, false, false), false, WorldDataConfiguration.DEFAULT
		);
		WorldOptions options = new WorldOptions(0L, true, false);
		WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packs, WorldDataConfiguration.DEFAULT, false, false);
		WorldLoader.InitConfig init = new WorldLoader.InitConfig(packConfig, Commands.CommandSelection.INTEGRATED, LevelBasedPermissionSet.GAMEMASTER);
		return WorldLoader.<LevelDataAndDimensions.WorldDataAndGenSettings, WorldStem>load(init, context -> {
			WorldDimensions dimensions = WorldPresets.createNormalWorldDimensions(context.datapackWorldRegistries());
			WorldDimensions.Complete complete = dimensions.bake(context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM));
			return new WorldLoader.DataLoadOutput<>(
				new LevelDataAndDimensions.WorldDataAndGenSettings(new PrimaryLevelData(settings, complete.specialWorldProperty(), complete.lifecycle()), new WorldGenSettings(options, dimensions)),
				complete.dimensionsRegistryAccess()
			);
		}, WorldStem::new, Util.backgroundExecutor(), main).thenApplyAsync(stem -> new Worldgen(stem, gameDirectory, fixer), Util.backgroundExecutor());
	}

	private final Loot loot;

	private Worldgen(WorldStem stem, Path gameDirectory, DataFixer fixer) {
		this.stem = stem;
		this.registries = stem.registries().compositeAccess();
		try {
			this.storage = LevelStorageSource.createDefault(gameDirectory.resolve("multi-filter")).createAccess("templates");
		} catch (IOException e) {
			stem.close();
			throw new UncheckedIOException(e);
		}
		HolderGetter<Block> blocks = this.registries.lookupOrThrow(Registries.BLOCK).filterFeatures(WorldDataConfiguration.DEFAULT.enabledFeatures());
		this.templates = new StructureTemplateManager(stem.resourceManager(), this.storage, fixer, blocks);
		this.loot = Loot.detached(stem.dataPackResources().fullRegistries(), this.registries);
		this.noises = this.registries.lookupOrThrow(Registries.NOISE);
		this.sets = this.registries.lookupOrThrow(Registries.STRUCTURE_SET);
		this.structures = this.registries.lookupOrThrow(Registries.STRUCTURE);
		Registry<LevelStem> stems = this.registries.lookupOrThrow(Registries.LEVEL_STEM);
		this.overworld = dimension(stems.getValueOrThrow(LevelStem.OVERWORLD), Level.OVERWORLD);
		this.nether = dimension(stems.getValueOrThrow(LevelStem.NETHER), Level.NETHER);
		Map<Integer, Integer> perStep = new HashMap<>();
		this.structures.stream().forEach(structure -> {
			int step = structure.step().ordinal();
			int index = perStep.merge(step, 1, Integer::sum) - 1;
			this.decorationSlot.put(structure, new int[] {step, index});
		});
	}

	private static Dimension dimension(LevelStem stem, ResourceKey<Level> level) {
		DimensionType type = stem.type().value();
		return new Dimension(level, stem.generator(), LevelHeightAccessor.create(type.minY(), type.height()));
	}

	public static final int ASSUMED_SPAWN_RANGE = 64;
	private static final int LAYOUT_SLACK = 96;
	static final int PORTAL_SLACK = 40;

	private StructureStart made(Map<Long, Optional<StructureStart>> made, SpawnType type, ChunkPos chunk, ChunkGeneratorStructureState state, Climate.Sampler sampler) {
		Holder<StructureSet> set = this.sets.getOrThrow(type.set);
		long key = chunk.pack() * 31L + type.set.hashCode();
		return made.computeIfAbsent(key, k -> Optional.ofNullable(this.generate(set, this.overworld, state, sampler, chunk))).orElse(null);
	}

	static double chunkDistance(ChunkPos chunk, double x, double z) {
		double dx = chunk.getMiddleBlockX() - x;
		double dz = chunk.getMiddleBlockZ() - z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	private record Spot(SpawnType type, ResourceKey<Structure> structure, ChunkPos chunk, StructureStart start, double distance, boolean predicted) {
	}

	private record NetherStart(ResourceKey<Structure> key, String kind, ChunkPos chunk, StructureStart start) {
	}

	public Candidate check(long seed, FilterConfig cfg) {
		long mark = System.nanoTime();
		RandomState overworldState = RandomState.createForGenerator(this.noises, seed, this.overworld.generator, this.overworld.height);
		mark = this.lap(0, mark);
		boolean needBastion = cfg.nether && cfg.bastionDistance > 0 && !cfg.bastionTypes.isEmpty();
		boolean needFortress = cfg.nether && cfg.fortressDistance > 0;
		boolean needNether = needBastion || needFortress;
		Holder<StructureSet> complexes = this.sets.getOrThrow(BuiltinStructureSets.NETHER_COMPLEXES);
		List<ChunkPos> netherChunks = List.of();
		if (needNether) {
			int reach = ((cfg.spawns.isEmpty() ? 0 : cfg.spawnDistance * 2 + 48) + ASSUMED_SPAWN_RANGE >> 3) + 8;
			int range = Math.max(needBastion ? cfg.bastionDistance + FastFilter.BASTION_EXTENT : 0, needFortress ? cfg.fortressDistance + FastFilter.FORTRESS_EXTENT : 0) + reach;
			netherChunks = near(complexes.value().placement(), seed, 0, 0, range);
			if (netherChunks.size() < (needBastion ? 1 : 0) + (needFortress ? 1 : 0)) return this.drop(0);
		}
		Map<ResourceKey<StructureSet>, List<ChunkPos>> spawnChunks = new HashMap<>();
		boolean any = cfg.spawns.isEmpty();
		for (SpawnType type : cfg.spawns) {
			List<ChunkPos> found = spawnChunks.computeIfAbsent(
				type.set, key -> near(this.sets.getOrThrow(key).value().placement(), seed, 0, 0, cfg.spawnDistance + ASSUMED_SPAWN_RANGE + 48)
			);
			any |= !found.isEmpty();
		}
		if (!any) return this.drop(1);
		ChunkPos origin = this.overworld.generator.getOrigin(overworldState);
		int spawnX = origin.getMiddleBlockX();
		int spawnZ = origin.getMiddleBlockZ();
		mark = this.lap(2, mark);
		int stage = 2;
		List<Spot> spots = new ArrayList<>();
		List<ChunkPos> villageChunks = new ArrayList<>();
		ChunkGeneratorStructureState overworldStructures = null;
		Climate.Sampler overworldSampler = null;
		Map<Long, Optional<StructureStart>> made = new HashMap<>();
		if (!cfg.spawns.isEmpty()) {
			overworldStructures = ChunkGeneratorStructureState.createForNormal(overworldState, seed, origin, this.overworld.generator.getBiomeSource(), this.sets);
			overworldSampler = overworldState.createClimateSampler(SamplerContext.builder().enableCaches().build());
			for (SpawnType type : cfg.spawns) {
				for (ChunkPos chunk : spawnChunks.get(type.set)) {
					int slack = type == SpawnType.RUINED_PORTAL ? PORTAL_SLACK : LAYOUT_SLACK;
					if (chunkDistance(chunk, spawnX, spawnZ) > cfg.spawnDistance + slack) continue;
					stage = Math.max(stage, 3);
					if (type == SpawnType.VILLAGE) {
						villageChunks.add(chunk);
						continue;
					}
					mark = this.lap(1, mark);
					StructureStart start = this.made(made, type, chunk, overworldStructures, overworldSampler);
					mark = this.lap(5, mark);
					if (start == null) continue;
					ResourceKey<Structure> structure = this.structures.getResourceKey(start.getStructure()).orElse(null);
					if (structure == null || !type.structures.contains(structure)) continue;
					stage = Math.max(stage, 4);
					double distance = distance(start.getBoundingBox(), spawnX, spawnZ);
					if (distance > cfg.spawnDistance + SPAWN_SLACK) continue;
					boolean predicted = false;
					if (type == SpawnType.RUINED_PORTAL) {
						PortalCheck portal = this.portal(start, seed, cfg);
						mark = this.lap(6, mark);
						if (portal.problem() != null) {
							stage = Math.max(stage, portal.stage());
							continue;
						}
						predicted = portal.lootRolled();
					}
					spots.add(new Spot(type, structure, chunk, start, distance, predicted));
				}
			}
			mark = this.lap(1, mark);
			if (spots.isEmpty() && villageChunks.isEmpty()) return this.drop(stage);
		}
		mark = System.nanoTime();
		List<NetherStart> netherStarts = new ArrayList<>();
		Climate.Sampler netherSampler = null;
		if (needNether) {
			RandomState netherState = RandomState.createForGenerator(this.noises, seed, this.nether.generator, this.nether.height);
			ChunkGeneratorStructureState netherStructures = this.nether.generator.createState(this.sets, netherState, seed);
			netherSampler = netherState.createClimateSampler(SamplerContext.builder().enableCaches().build());
			for (ChunkPos chunk : netherChunks) {
				StructureStart start = this.generate(complexes, this.nether, netherStructures, netherSampler, chunk);
				if (start == null) continue;
				ResourceKey<Structure> key = this.structures.getResourceKey(start.getStructure()).orElse(null);
				if (DEBUG == seed) System.out.println("bank: debug: slow start " + chunk + " " + key + " box " + start.getBoundingBox() + " near " + (int) nearest(start, 5, 12) + " kind " + bastionKind(start));
				if (BuiltinStructures.BASTION_REMNANT.equals(key)) {
					String kind = bastionKind(start);
					if (kind != null && cfg.bastionTypes.contains(kind)) netherStarts.add(new NetherStart(key, kind, chunk, start));
				} else if (BuiltinStructures.FORTRESS.equals(key)) {
					netherStarts.add(new NetherStart(key, null, chunk, start));
				}
			}
		}
		mark = this.lap(4, mark);
		if (cfg.spawns.isEmpty()) {
			Scored nether = needNether ? this.netherAt(netherStarts, netherSampler, Math.floorDiv(spawnX, 8), Math.floorDiv(spawnZ, 8), cfg, needBastion, needFortress) : new Scored(Candidate.Nether.NONE, 0);
			if (nether == null) return this.drop(8);
			this.funnel.incrementAndGet(10);
			return new Candidate(seed, List.of(), nether.nether(), nether.score());
		}
		List<Candidate.Target> targets = new ArrayList<>();
		Scored villageNether = null;
		for (Spot spot : spots) {
			BlockPos center = spot.start().getBoundingBox().getCenter();
			int entryX = Math.floorDiv(spot.type() == SpawnType.RUINED_PORTAL ? center.getX() : spawnX, 8);
			int entryZ = Math.floorDiv(spot.type() == SpawnType.RUINED_PORTAL ? center.getZ() : spawnZ, 8);
			Scored nether = needNether ? this.netherAt(netherStarts, netherSampler, entryX, entryZ, cfg, needBastion, needFortress) : new Scored(Candidate.Nether.NONE, 0);
			if (nether == null) continue;
			targets.add(new Candidate.Target(spot.type(), spot.structure(), spot.chunk(), spot.start().getBoundingBox(), spot.predicted(), nether.nether(), spot.distance() + nether.score()));
		}
		if (!villageChunks.isEmpty() && (targets.isEmpty() || !QUICK)) {
			Scored nether = needNether ? this.netherAt(netherStarts, netherSampler, Math.floorDiv(spawnX, 8), Math.floorDiv(spawnZ, 8), cfg, needBastion, needFortress) : new Scored(Candidate.Nether.NONE, 0);
			mark = System.nanoTime();
			for (ChunkPos chunk : nether == null ? List.<ChunkPos>of() : villageChunks) {
				StructureStart start = this.made(made, SpawnType.VILLAGE, chunk, overworldStructures, overworldSampler);
				if (start == null) continue;
				ResourceKey<Structure> structure = this.structures.getResourceKey(start.getStructure()).orElse(null);
				if (structure == null || !SpawnType.VILLAGE.structures.contains(structure)) continue;
				double distance = distance(start.getBoundingBox(), spawnX, spawnZ);
				if (distance > cfg.spawnDistance + SPAWN_SLACK || !villageFits(start, cfg)) continue;
				targets.add(new Candidate.Target(SpawnType.VILLAGE, structure, chunk, start.getBoundingBox(), false, nether.nether(), distance + nether.score()));
			}
			if (nether != null) this.lap(3, mark);
			villageNether = nether;
		}
		if (targets.isEmpty()) return this.drop(villageChunks.isEmpty() || villageNether == null ? 8 : 9);
		this.funnel.incrementAndGet(10);
		double best = targets.stream().mapToDouble(Candidate.Target::score).min().orElse(0);
		return new Candidate(seed, List.copyOf(targets), Candidate.Nether.NONE, best);
	}

	private record Scored(Candidate.Nether nether, double score) {
	}

	private Scored netherAt(List<NetherStart> starts, Climate.Sampler sampler, int x, int z, FilterConfig cfg, boolean needBastion, boolean needFortress) {
		if (!cfg.avoidBiomes.isEmpty()) {
			Holder<Biome> biome = this.nether.generator.getBiomeSource().createResolver(sampler).getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(64), QuartPos.fromBlock(z));
			if (biome.unwrapKey().map(k -> cfg.avoidBiomes.contains(k.identifier())).orElse(false)) return null;
		}
		NetherStart bastion = null;
		NetherStart fortress = null;
		double bastionDistance = Double.MAX_VALUE;
		double fortressDistance = Double.MAX_VALUE;
		for (NetherStart start : starts) {
			double distance = nearest(start.start(), x, z);
			if (start.kind() != null) {
				if (distance <= cfg.bastionDistance && distance < bastionDistance) {
					bastion = start;
					bastionDistance = distance;
				}
			} else if (distance <= cfg.fortressDistance && distance < fortressDistance) {
				fortress = start;
				fortressDistance = distance;
			}
		}
		if (needBastion && bastion == null) return null;
		if (needFortress && fortress == null) return null;
		StringBuilder summary = new StringBuilder();
		List<Candidate.Target> structures = new ArrayList<>();
		double score = 0;
		if (bastion != null) {
			summary.append(bastion.kind()).append(" bastion ").append((int) bastionDistance);
			structures.add(new Candidate.Target(null, bastion.key(), bastion.chunk(), bastion.start().getBoundingBox(), false, Candidate.Nether.NONE, bastionDistance));
			score += bastionDistance;
		}
		if (fortress != null) {
			summary.append(summary.isEmpty() ? "" : ", ").append("fortress ").append((int) fortressDistance);
			structures.add(new Candidate.Target(null, fortress.key(), fortress.chunk(), fortress.start().getBoundingBox(), false, Candidate.Nether.NONE, fortressDistance));
			score += fortressDistance;
		}
		summary.append(" from nether ").append(x).append(' ').append(z);
		return new Scored(new Candidate.Nether(summary.toString(), List.copyOf(structures)), score);
	}

	static double nearest(StructureStart start, double x, double z) {
		double best = Double.MAX_VALUE;
		for (StructurePiece piece : start.getPieces()) {
			BoundingBox box = piece.getBoundingBox();
			double dx = Math.max(0, Math.max(box.minX() - x, x - box.maxX()));
			double dz = Math.max(0, Math.max(box.minZ() - z, z - box.maxZ()));
			best = Math.min(best, Math.sqrt(dx * dx + dz * dz));
		}
		return best;
	}

	record PortalCheck(String problem, boolean lootRolled, int stage) {
		PortalCheck(String problem, boolean lootRolled) {
			this(problem, lootRolled, 7);
		}
	}

	static final long DEBUG = Long.getLong("multi.bank.debug", 0L);
	public static final boolean QUICK = Boolean.getBoolean("multi.filter.quick");

	PortalCheck portal(StructureStart start, long seed, FilterConfig cfg) {
		if (start.getPieces().isEmpty() || !(start.getPieces().getFirst() instanceof RuinedPortalPiece piece)) {
			return new PortalCheck(null, false);
		}
		StructureTemplate template = Peek.template(piece);
		StructurePlaceSettings settings = Peek.settings(piece);
		BlockPos at = Peek.position(piece);
		if (!cfg.portalBuried) {
			RuinedPortalPiece.VerticalPlacement placement = Peek.placement(piece);
			if (placement == RuinedPortalPiece.VerticalPlacement.UNDERGROUND || placement == RuinedPortalPiece.VerticalPlacement.IN_MOUNTAIN) return new PortalCheck("buried", false, 6);
		}
		Map<BlockPos, Integer> cells = new HashMap<>();
		for (Block block : List.of(Blocks.OBSIDIAN, Blocks.CRYING_OBSIDIAN)) {
			for (StructureTemplate.StructureBlockInfo info : template.filterBlocks(at, settings, block)) {
				StructureTemplate.StructureBlockInfo out = info;
				for (StructureProcessor processor : settings.getProcessors()) {
					if (out == null) break;
					if (processor instanceof BlockAgeProcessor) out = processor.processBlock(null, at, at, info.pos(), out, settings);
				}
				if (out == null) continue;
				cells.put(out.pos(), out.state().is(Blocks.CRYING_OBSIDIAN) ? PortalFrame.CRYING : out.state().is(Blocks.OBSIDIAN) ? PortalFrame.OBSIDIAN : PortalFrame.OTHER);
			}
		}
		PortalFrame frame = PortalFrame.read(cells.keySet(), pos -> cells.getOrDefault(pos, PortalFrame.OTHER));
		Map<Identifier, Integer> items = this.portalLoot(start.getStructure(), template, settings, at, seed);
		if (cfg.portalCompletable) {
			String problem = frame.problem(items == null ? Integer.MAX_VALUE : items.getOrDefault(Loot.OBSIDIAN, 0));
			if (problem != null) return new PortalCheck(problem, false, 5);
		}
		if (items == null) return new PortalCheck(null, false);
		if (cfg.portalLighter && !Loot.hasLighter(items)) return new PortalCheck("no lighter", true);
		return new PortalCheck(Loot.missing(items, cfg.items.get(SpawnType.RUINED_PORTAL)), true);
	}

	Map<Identifier, Integer> portalLoot(Structure structure, StructureTemplate template, StructurePlaceSettings settings, BlockPos at, long seed) {
		int[] slot = this.decorationSlot.get(structure);
		if (slot == null) {
			this.lootStats.incrementAndGet(0);
			return null;
		}
		List<StructureTemplate.StructureBlockInfo> chests = template.filterBlocks(at, settings, Blocks.CHEST);
		if (chests.size() != 1 || chests.getFirst().nbt() == null) {
			this.lootStats.incrementAndGet(1);
			return null;
		}
		Identifier table = Identifier.tryParse(chests.getFirst().nbt().getStringOr("LootTable", ""));
		if (table == null || table.getPath().isEmpty()) {
			this.lootStats.incrementAndGet(2);
			return null;
		}
		this.lootStats.incrementAndGet(3);
		BlockPos center = template.getBoundingBox(settings, at).getCenter();
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		long decoration = random.setDecorationSeed(seed, (center.getX() >> 4) << 4, (center.getZ() >> 4) << 4);
		random.setFeatureSeed(decoration, slot[1], slot[0]);
		Map<Identifier, Integer> items = new HashMap<>();
		this.loot.roll(ResourceKey.create(Registries.LOOT_TABLE, table), random.nextLong(), chests.getFirst().pos(), items);
		return items;
	}

	public StructureMath.Spread spread(ResourceKey<StructureSet> key) {
		StructurePlacement placement = this.sets.getOrThrow(key).value().placement();
		if (!(placement instanceof RandomSpreadStructurePlacement spread)) return null;
		int salt = Peek.salt(spread);
		return new StructureMath.Spread(spread.spacing(), spread.separation(), salt, spread.spreadType() == net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType.TRIANGULAR);
	}

	public FastFilter fastFilter(FilterConfig cfg, int spawnRange) {
		StructureMath.Spread nether = this.spread(BuiltinStructureSets.NETHER_COMPLEXES);
		if (nether == null) return null;
		List<StructureMath.Spread> spawns = new ArrayList<>();
		for (ResourceKey<StructureSet> key : cfg.spawns.stream().map(type -> type.set).distinct().toList()) {
			StructureMath.Spread spread = this.spread(key);
			if (spread == null) return null;
			spawns.add(spread);
		}
		return new FastFilter(nether, spawns, cfg, spawnRange);
	}

	public double originDistance(long seed) {
		RandomState state = RandomState.createForGenerator(this.noises, seed, this.overworld.generator, this.overworld.height);
		ChunkPos origin = this.overworld.generator.getOrigin(state);
		return Math.sqrt((double) origin.getMiddleBlockX() * origin.getMiddleBlockX() + (double) origin.getMiddleBlockZ() * origin.getMiddleBlockZ());
	}

	public int[] selfTest(long seed, StructureMath math, List<ResourceKey<StructureSet>> overworldSets) {
		int[] tally = new int[5];
		Holder<StructureSet> complexes = this.sets.getOrThrow(BuiltinStructureSets.NETHER_COMPLEXES);
		RandomSpreadStructurePlacement netherPlacement = (RandomSpreadStructurePlacement) complexes.value().placement();
		StructureMath.Spread netherSpread = this.spread(BuiltinStructureSets.NETHER_COMPLEXES);
		for (ResourceKey<StructureSet> key : overworldSets) {
			RandomSpreadStructurePlacement placement = (RandomSpreadStructurePlacement) this.sets.getOrThrow(key).value().placement();
			StructureMath.Spread spread = this.spread(key);
			for (int rx = -2; rx <= 2; rx++) {
				for (int rz = -2; rz <= 2; rz++) {
					ChunkPos real = placement.getPotentialStructureChunk(seed, rx * placement.spacing(), rz * placement.spacing());
					math.candidate(seed & StructureMath.MASK48, spread, rx, rz);
					tally[0]++;
					if (real.x() != math.candidateX || real.z() != math.candidateZ) tally[1]++;
				}
			}
		}
		RandomState netherState = RandomState.createForGenerator(this.noises, seed, this.nether.generator, this.nether.height);
		ChunkGeneratorStructureState structures = this.nether.generator.createState(this.sets, netherState, seed);
		Climate.Sampler sampler = netherState.createClimateSampler(SamplerContext.builder().enableCaches().build());
		for (int rx = -1; rx <= 1; rx++) {
			for (int rz = -1; rz <= 1; rz++) {
				ChunkPos real = netherPlacement.getPotentialStructureChunk(seed, rx * netherPlacement.spacing(), rz * netherPlacement.spacing());
				math.candidate(seed & StructureMath.MASK48, netherSpread, rx, rz);
				tally[0]++;
				if (real.x() != math.candidateX || real.z() != math.candidateZ) {
					tally[1]++;
					continue;
				}
				StructureStart start = this.generate(complexes, this.nether, structures, sampler, real);
				if (start == null) continue;
				ResourceKey<Structure> key = this.structures.getResourceKey(start.getStructure()).orElse(null);
				int predicted = math.netherComplex(seed & StructureMath.MASK48, real.x(), real.z());
				tally[2]++;
				if (BuiltinStructures.FORTRESS.equals(key)) {
					if (predicted != StructureMath.FORTRESS) tally[3]++;
				} else {
					String kind = bastionKind(start);
					if (predicted == StructureMath.FORTRESS || !FastFilter.BASTION_KINDS.get(predicted).equals(kind)) tally[4]++;
				}
			}
		}
		return tally;
	}

	StructureStart generate(Holder<StructureSet> set, Dimension dimension, ChunkGeneratorStructureState state, Climate.Sampler sampler, ChunkPos chunk) {
		if (!set.value().placement().isStructureChunk(state, chunk.x(), chunk.z())) return null;
		if (dimension != this.nether) return set.value().tryGenerateStartInChunk(dimension.generator, this.registries, state, chunk, dimension.height, this.templates, dimension.level, sampler);
		synchronized (FortressLock.LOCK) {
			return set.value().tryGenerateStartInChunk(dimension.generator, this.registries, state, chunk, dimension.height, this.templates, dimension.level, sampler);
		}
	}

	static List<ChunkPos> near(StructurePlacement placement, long seed, int x, int z, int range) {
		if (!(placement instanceof RandomSpreadStructurePlacement spread)) return List.of();
		int spacing = spread.spacing();
		int reach = (range >> 4) + 1;
		int cx = x >> 4;
		int cz = z >> 4;
		List<ChunkPos> found = new ArrayList<>();
		for (int gx = Math.floorDiv(cx - reach, spacing); gx <= Math.floorDiv(cx + reach, spacing); gx++) {
			for (int gz = Math.floorDiv(cz - reach, spacing); gz <= Math.floorDiv(cz + reach, spacing); gz++) {
				ChunkPos chunk = spread.getPotentialStructureChunk(seed, gx * spacing, gz * spacing);
				double dx = chunk.getMiddleBlockX() - x;
				double dz = chunk.getMiddleBlockZ() - z;
				if (dx * dx + dz * dz <= (double) range * range) found.add(chunk);
			}
		}
		return found;
	}

	static double distance(BoundingBox box, double x, double z) {
		double dx = (box.minX() + box.maxX()) * 0.5 - x;
		double dz = (box.minZ() + box.maxZ()) * 0.5 - z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	private static boolean villageFits(StructureStart start, FilterConfig cfg) {
		boolean smith = !cfg.blacksmith;
		for (StructurePiece piece : start.getPieces()) {
			if (!(piece instanceof PoolElementStructurePiece pool)) continue;
			String name = pool.getElement().toString();
			if (!cfg.abandonedVillages && name.contains("/zombie/")) return false;
			if (name.contains("weaponsmith")) smith = true;
		}
		return smith;
	}

	static String bastionKind(StructureStart start) {
		return bastionKind(start.getPieces());
	}

	static String bastionKind(List<StructurePiece> pieces) {
		if (pieces.isEmpty() || !(pieces.getFirst() instanceof PoolElementStructurePiece first)) return null;
		String name = first.getElement().toString();
		if (name.contains("bastion/units/")) return "housing";
		if (name.contains("bastion/hoglin_stable/")) return "stables";
		if (name.contains("bastion/treasure/")) return "treasure";
		if (name.contains("bastion/bridge/")) return "bridge";
		return null;
	}

	@Override
	public void close() {
		this.stem.close();
		this.storage.safeClose();
	}
}
