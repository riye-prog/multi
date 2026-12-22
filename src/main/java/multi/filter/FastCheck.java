package multi.filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.structures.RuinedPortalPiece;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

final class FastCheck {
	private static final int ENTRY_SLACK = 3;

	private final Worldgen gen;
	private final FilterConfig cfg;
	private final Holder<StructureSet> complexes;
	private final Holder<StructureSet> portals;
	private final Holder<Structure> bastion;
	private final Holder<Structure> fortress;
	private final ChunkGenerator flat;
	private final boolean needBastion;
	private final boolean needFortress;
	private final int portalReach;
	private final ThreadLocal<SpawnSearch> search;
	private final Holder<Structure> standard;
	private final ThreadLocal<RandomState> dummy;
	private final ThreadLocal<Climate.Sampler> dummySampler;

	record Layout(List<BoundingBox> pieces, BoundingBox box, BlockPos stub, String kind) {
		double nearest(double x, double z) {
			double best = Double.MAX_VALUE;
			for (BoundingBox piece : this.pieces) {
				double dx = Math.max(0, Math.max(piece.minX() - x, x - piece.maxX()));
				double dz = Math.max(0, Math.max(piece.minZ() - z, z - piece.maxZ()));
				best = Math.min(best, dx * dx + dz * dz);
			}
			return Math.sqrt(best);
		}
	}

	record Complex(ChunkPos chunk, boolean mathBastion, BlockPos bastionStub, Layout bastion, Layout fortress) {
	}

	record Plan(long structureSeed, List<ChunkPos> portals, List<Complex> complexes, List<Guess> guesses) {
	}

	record Guess(ChunkPos chunk, Structure structure, StructureTemplate template, StructurePlaceSettings settings, BlockPos at) {
	}

	private List<Guess> guesses(long structureSeed, List<ChunkPos> portals) {
		List<Guess> guesses = new ArrayList<>();
		RandomState state = this.dummy.get();
		Climate.Sampler sampler = this.dummySampler.get();
		for (ChunkPos chunk : portals) {
			Structure.GenerationContext context = new Structure.GenerationContext(
				this.gen.registries, this.flat, this.gen.overworld.generator().getBiomeSource(), sampler, state, this.gen.templates, structureSeed, chunk, this.gen.overworld.height(), biome -> true
			);
			Structure.GenerationStub stub = this.standard.value().findValidGenerationPoint(context).orElse(null);
			if (stub == null) continue;
			PiecesContainer container = stub.getPiecesBuilder().build();
			if (container.pieces().isEmpty() || !(container.pieces().getFirst() instanceof RuinedPortalPiece piece)) continue;
			RuinedPortalPiece.VerticalPlacement placement = Peek.placement(piece);
			if (!this.cfg.portalBuried && (placement == RuinedPortalPiece.VerticalPlacement.UNDERGROUND || placement == RuinedPortalPiece.VerticalPlacement.IN_MOUNTAIN)) continue;
			guesses.add(new Guess(chunk, this.standard.value(), Peek.template(piece), Peek.settings(piece), Peek.position(piece)));
		}
		return guesses;
	}

	private static Plan finish(long structureSeed, List<ChunkPos> portals, List<Complex> complexes, List<Guess> guesses) {
		List<Guess> kept = guesses.stream().filter(guess -> portals.contains(guess.chunk())).toList();
		return kept.isEmpty() ? null : new Plan(structureSeed, kept.stream().map(Guess::chunk).toList(), complexes, kept);
	}

	FastCheck(Worldgen gen, FilterConfig cfg, int spawnRange) {
		this.gen = gen;
		this.cfg = cfg;
		this.complexes = gen.sets.getOrThrow(BuiltinStructureSets.NETHER_COMPLEXES);
		this.portals = gen.sets.getOrThrow(BuiltinStructureSets.RUINED_PORTALS);
		this.bastion = gen.structures.getOrThrow(BuiltinStructures.BASTION_REMNANT);
		this.fortress = gen.structures.getOrThrow(BuiltinStructures.FORTRESS);
		this.flat = new FlatTerrain(gen.overworld.generator(), 70);
		this.needBastion = cfg.nether && cfg.bastionDistance > 0 && !cfg.bastionTypes.isEmpty();
		this.needFortress = cfg.nether && cfg.fortressDistance > 0;
		this.portalReach = spawnRange + cfg.spawnDistance + Worldgen.PORTAL_SLACK;
		this.standard = gen.structures.getOrThrow(BuiltinStructures.RUINED_PORTAL_STANDARD);
		this.dummy = ThreadLocal.withInitial(() -> RandomState.createForGenerator(gen.noises, 0L, gen.overworld.generator(), gen.overworld.height()));
		this.dummySampler = ThreadLocal.withInitial(() -> this.dummy.get().createClimateSampler(SamplerContext.builder().build()));
		this.search = ThreadLocal.withInitial(() -> new SpawnSearch((net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator) gen.overworld.generator()));
	}

	Plan plan(long structureSeed, StructureMath math) {
		List<ChunkPos> nearOrigin = Worldgen.near(this.portals.value().placement(), structureSeed, 0, 0, this.portalReach);
		if (nearOrigin.isEmpty()) return null;
		List<Guess> guesses = this.guesses(structureSeed, nearOrigin);
		if (guesses.isEmpty()) return null;
		List<ChunkPos> portalChunks = guesses.stream().map(Guess::chunk).toList();
		if (!this.needBastion && !this.needFortress) return finish(structureSeed, portalChunks, List.of(), guesses);
		int bastionReach = this.cfg.bastionDistance + BASTION_REACH;
		int fortressReach = this.cfg.fortressDistance + FORTRESS_REACH;
		int netherRange = Math.max(bastionReach, fortressReach) + (this.portalReach >> 3) + 8;
		List<ChunkPos> complexChunks = Worldgen.near(this.complexes.value().placement(), structureSeed, 0, 0, netherRange);
		int[] kinds = new int[complexChunks.size()];
		for (int i = 0; i < kinds.length; i++) kinds[i] = math.netherComplex(structureSeed, complexChunks.get(i).x(), complexChunks.get(i).z());
		List<ChunkPos> keptPortals = new ArrayList<>();
		for (ChunkPos portal : portalChunks) {
			int ex = Math.floorDiv(portal.getMiddleBlockX(), 8);
			int ez = Math.floorDiv(portal.getMiddleBlockZ(), 8);
			boolean bastionNear = !this.needBastion;
			boolean fortressNear = !this.needFortress;
			for (int i = 0; i < kinds.length; i++) {
				double d = Worldgen.chunkDistance(complexChunks.get(i), ex, ez);
				if (this.allowedBastion(kinds[i]) && d <= bastionReach + ENTRY_SLACK) bastionNear = true;
				if (d <= fortressReach + ENTRY_SLACK) fortressNear = true;
			}
			if (bastionNear && fortressNear) keptPortals.add(portal);
		}
		if (keptPortals.isEmpty()) return null;
		RandomState netherState = RandomState.createForGenerator(this.gen.noises, structureSeed, this.gen.nether.generator(), this.gen.nether.height());
		Climate.Sampler sampler = netherState.createClimateSampler(SamplerContext.builder().enableCaches().build());
		Layout[] bastions = new Layout[kinds.length];
		BlockPos[] stubs = new BlockPos[kinds.length];
		for (int i = 0; i < kinds.length; i++) {
			if (kinds[i] == StructureMath.FORTRESS) continue;
			boolean asBastion = this.anyWithin(keptPortals, complexChunks.get(i), bastionReach + ENTRY_SLACK);
			boolean asFortress = this.needFortress && this.anyWithin(keptPortals, complexChunks.get(i), fortressReach + ENTRY_SLACK);
			if (!asBastion && !asFortress) continue;
			Structure.GenerationStub stub = this.stub(this.bastion, netherState, sampler, structureSeed, complexChunks.get(i));
			if (stub == null) continue;
			stubs[i] = stub.position();
			if (asBastion) bastions[i] = this.layout(stub, true);
		}
		if (this.needBastion) {
			List<ChunkPos> withBastion = new ArrayList<>();
			for (ChunkPos portal : keptPortals) {
				int ex = Math.floorDiv(portal.getMiddleBlockX(), 8);
				int ez = Math.floorDiv(portal.getMiddleBlockZ(), 8);
				for (Layout layout : bastions) {
					if (layout != null && this.cfg.bastionTypes.contains(layout.kind()) && layout.nearest(ex, ez) <= this.cfg.bastionDistance + ENTRY_SLACK + 2) {
						withBastion.add(portal);
						break;
					}
				}
			}
			keptPortals = withBastion;
			if (keptPortals.isEmpty()) return null;
		}
		List<Complex> built = new ArrayList<>();
		for (int i = 0; i < kinds.length; i++) {
			ChunkPos chunk = complexChunks.get(i);
			Layout fortressLayout = null;
			if (this.needFortress && this.anyWithin(keptPortals, chunk, fortressReach + ENTRY_SLACK) && (kinds[i] == StructureMath.FORTRESS || stubs[i] != null)) {
				Structure.GenerationStub stub = this.stub(this.fortress, netherState, sampler, structureSeed, chunk);
				if (stub != null) fortressLayout = this.layout(stub, false);
			}
			if (bastions[i] != null || fortressLayout != null) built.add(new Complex(chunk, kinds[i] != StructureMath.FORTRESS, stubs[i], bastions[i], fortressLayout));
		}
		List<ChunkPos> feasible = new ArrayList<>();
		for (ChunkPos portal : keptPortals) {
			int ex = Math.floorDiv(portal.getMiddleBlockX(), 8);
			int ez = Math.floorDiv(portal.getMiddleBlockZ(), 8);
			if (this.netherFits(built, null, ex, ez, ENTRY_SLACK + 2) != null) feasible.add(portal);
		}
		return feasible.isEmpty() ? null : finish(structureSeed, feasible, List.copyOf(built), guesses);
	}

	private static final net.minecraft.world.level.LevelHeightAccessor SURFACE_BAND = net.minecraft.world.level.LevelHeightAccessor.create(0, 256);
	private static final int BASTION_REACH = Integer.getInteger("multi.bank.bastionreach", 64);
	private static final int FORTRESS_REACH = Integer.getInteger("multi.bank.fortressreach", 100);

	private boolean allowedBastion(int kind) {
		return kind != StructureMath.FORTRESS && this.cfg.bastionTypes.contains(FastFilter.BASTION_KINDS.get(kind));
	}

	private boolean anyWithin(List<ChunkPos> portals, ChunkPos complex, int reach) {
		for (ChunkPos portal : portals) {
			if (Worldgen.chunkDistance(complex, Math.floorDiv(portal.getMiddleBlockX(), 8), Math.floorDiv(portal.getMiddleBlockZ(), 8)) <= reach) return true;
		}
		return false;
	}

	private boolean frameCouldWork(StructureTemplate template, StructurePlaceSettings settings, BlockPos at, Map<Identifier, Integer> items) {
		Map<BlockPos, Integer> cells = new java.util.HashMap<>();
		for (StructureTemplate.StructureBlockInfo info : template.filterBlocks(at, settings, net.minecraft.world.level.block.Blocks.OBSIDIAN)) cells.put(info.pos(), PortalFrame.OBSIDIAN);
		for (StructureTemplate.StructureBlockInfo info : template.filterBlocks(at, settings, net.minecraft.world.level.block.Blocks.CRYING_OBSIDIAN)) cells.put(info.pos(), PortalFrame.CRYING);
		PortalFrame frame = PortalFrame.read(cells.keySet(), pos -> cells.getOrDefault(pos, PortalFrame.OTHER));
		return frame.problem(items == null ? Integer.MAX_VALUE : items.getOrDefault(Loot.OBSIDIAN, 0)) == null;
	}

	private Structure.GenerationStub stub(Holder<Structure> structure, RandomState state, Climate.Sampler sampler, long seed, ChunkPos chunk) {
		Structure.GenerationContext context = new Structure.GenerationContext(
			this.gen.registries, this.gen.nether.generator(), this.gen.nether.generator().getBiomeSource(), sampler, state, this.gen.templates, seed, chunk, this.gen.nether.height(), biome -> true
		);
		return structure.value().findValidGenerationPoint(context).orElse(null);
	}

	private Layout layout(Structure.GenerationStub stub, boolean bastion) {
		PiecesContainer container;
		if (bastion) {
			container = stub.getPiecesBuilder().build();
		} else {
			synchronized (FortressLock.LOCK) {
				container = stub.getPiecesBuilder().build();
			}
		}
		if (container == null || container.pieces().isEmpty()) return null;
		List<StructurePiece> pieces = container.pieces();
		List<BoundingBox> boxes = pieces.stream().map(StructurePiece::getBoundingBox).toList();
		String kind = bastion ? Worldgen.bastionKind(pieces) : null;
		if (bastion && kind == null) return null;
		return new Layout(boxes, BoundingBox.encapsulatingBoxes(boxes).orElseThrow(), stub.position(), kind);
	}

	private record Fit(Candidate.Nether nether, double score) {
	}

	private Fit netherFits(List<Complex> built, boolean[] bastionStays, int x, int z, int slack) {
		Complex bestBastion = null;
		Complex bestFortress = null;
		double bastionDistance = Double.MAX_VALUE;
		double fortressDistance = Double.MAX_VALUE;
		for (int i = 0; i < built.size(); i++) {
			Complex complex = built.get(i);
			boolean isBastion = complex.mathBastion() && complex.bastion() != null && (bastionStays == null || bastionStays[i]);
			boolean couldBeFortress = !complex.mathBastion() || (complex.bastionStub() != null && (bastionStays == null || !bastionStays[i]));
			if (isBastion && this.cfg.bastionTypes.contains(complex.bastion().kind())) {
				double d = complex.bastion().nearest(x, z);
				if (d <= this.cfg.bastionDistance + slack && d < bastionDistance) {
					bastionDistance = d;
					bestBastion = complex;
				}
			}
			if (couldBeFortress && complex.fortress() != null) {
				double d = complex.fortress().nearest(x, z);
				if (d <= this.cfg.fortressDistance + slack && d < fortressDistance) {
					fortressDistance = d;
					bestFortress = complex;
				}
			}
		}
		if (this.needBastion && bestBastion == null) return null;
		if (this.needFortress && bestFortress == null) return null;
		StringBuilder summary = new StringBuilder();
		List<Candidate.Target> structures = new ArrayList<>();
		double score = 0;
		if (bestBastion != null) {
			summary.append(bestBastion.bastion().kind()).append(" bastion ").append((int) bastionDistance);
			structures.add(new Candidate.Target(null, BuiltinStructures.BASTION_REMNANT, bestBastion.chunk(), bestBastion.bastion().box(), false, Candidate.Nether.NONE, bastionDistance));
			score += bastionDistance;
		}
		if (bestFortress != null) {
			summary.append(summary.isEmpty() ? "" : ", ").append("fortress ").append((int) fortressDistance);
			structures.add(new Candidate.Target(null, BuiltinStructures.FORTRESS, bestFortress.chunk(), bestFortress.fortress().box(), false, Candidate.Nether.NONE, fortressDistance));
			score += fortressDistance;
		}
		summary.append(" from nether ").append(x).append(' ').append(z);
		return new Fit(new Candidate.Nether(summary.toString(), List.copyOf(structures)), score);
	}

	void debug(long seed, StructureMath math) {
		Plan plan = this.plan(seed & StructureMath.MASK48, math);
		if (plan == null) {
			System.out.println("bank: debug: no plan");
			return;
		}
		for (Complex complex : plan.complexes()) {
			System.out.println("bank: debug: complex " + complex.chunk() + " math " + math.netherComplex(seed & StructureMath.MASK48, complex.chunk().x(), complex.chunk().z())
				+ " bastion " + (complex.bastion() == null ? "-" : complex.bastion().kind() + " stub " + complex.bastion().stub() + " near " + (int) complex.bastion().nearest(5, 12))
				+ " fortress " + (complex.fortress() == null ? "-" : "near " + (int) complex.fortress().nearest(5, 12) + " box " + complex.fortress().box()));
		}
		Candidate fast = this.check(plan, seed);
		System.out.println("bank: debug: fast " + (fast == null ? "null" : fast.targets().getFirst().nether().summary() + " " + fast.targets().getFirst().nether().structures()));
	}

	String spawnTest(int count) {
		java.util.SplittableRandom random = new java.util.SplittableRandom(7);
		SpawnSearch mine = new SpawnSearch((net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator) this.gen.overworld.generator());
		int wrong = 0;
		long mineNanos = 0;
		long realNanos = 0;
		for (int i = 0; i < count; i++) {
			long seed = random.nextLong();
			RandomState state = RandomState.createForGenerator(this.gen.noises, seed, this.gen.overworld.generator(), this.gen.overworld.height());
			long a = System.nanoTime();
			ChunkPos fast = mine.find(state, (x, z) -> true);
			long b = System.nanoTime();
			RandomState again = RandomState.createForGenerator(this.gen.noises, seed, this.gen.overworld.generator(), this.gen.overworld.height());
			long c = System.nanoTime();
			ChunkPos real = this.gen.overworld.generator().getOrigin(again);
			long d = System.nanoTime();
			mineNanos += b - a;
			realNanos += d - c;
			if (!fast.equals(real)) {
				wrong++;
				if (wrong <= 5) System.out.println("bank: spawn test: seed " + seed + " fast " + fast + " real " + real);
			}
		}
		return count + " seeds, " + wrong + " wrong, fast " + String.format("%.2f", mineNanos / 1e6 / count) + " ms, real " + String.format("%.2f", realNanos / 1e6 / count) + " ms, samples per seed " + (mine.samples / count);
	}

	private record Probe(ChunkPos chunk, BoundingBox box) {
	}

	Candidate check(Plan plan, long seed) {
		long mark = System.nanoTime();
		int guessStage = 3;
		boolean anyGuess = false;
		for (Guess guess : plan.guesses()) {
			Map<Identifier, Integer> items = this.gen.portalLoot(guess.structure(), guess.template(), guess.settings(), guess.at(), seed);
			if (items != null && ((this.cfg.portalLighter && !Loot.hasLighter(items)) || Loot.missing(items, this.cfg.items.get(SpawnType.RUINED_PORTAL)) != null)) {
				guessStage = Math.max(guessStage, 7);
				continue;
			}
			if (this.cfg.portalCompletable && !this.frameCouldWork(guess.template(), guess.settings(), guess.at(), items)) {
				guessStage = Math.max(guessStage, 5);
				continue;
			}
			anyGuess = true;
			break;
		}
		if (!anyGuess) {
			this.gen.lap(6, mark);
			return this.gen.drop(guessStage);
		}
		Worldgen.Dimension overworld = this.gen.overworld;
		RandomState state = RandomState.createForGenerator(this.gen.noises, seed, overworld.generator(), overworld.height());
		Climate.Sampler sampler = state.createClimateSampler(SamplerContext.builder().enableCaches().build());
		ChunkGeneratorStructureState early = Peek.bareState(state, overworld.generator().getBiomeSource(), seed, ChunkPos.ZERO);
		int stage = 3;
		List<Probe> probes = new ArrayList<>();
		for (ChunkPos chunk : plan.portals()) {
			StructureStart probe = this.portals.value().tryGenerateStartInChunk(this.flat, this.gen.registries, early, chunk, overworld.height(), this.gen.templates, Level.OVERWORLD, sampler);
			if (probe == null || probe.getPieces().isEmpty() || !(probe.getPieces().getFirst() instanceof RuinedPortalPiece piece)) continue;
			stage = Math.max(stage, 4);
			if (!this.cfg.portalBuried) {
				RuinedPortalPiece.VerticalPlacement placement = Peek.placement(piece);
				if (placement == RuinedPortalPiece.VerticalPlacement.UNDERGROUND || placement == RuinedPortalPiece.VerticalPlacement.IN_MOUNTAIN) {
					stage = Math.max(stage, 6);
					continue;
				}
			}
			StructureTemplate template = Peek.template(piece);
			StructurePlaceSettings settings = Peek.settings(piece);
			Map<Identifier, Integer> items = this.gen.portalLoot(probe.getStructure(), template, settings, Peek.position(piece), seed);
			if (items != null && ((this.cfg.portalLighter && !Loot.hasLighter(items)) || Loot.missing(items, this.cfg.items.get(SpawnType.RUINED_PORTAL)) != null)) {
				stage = Math.max(stage, 7);
				continue;
			}
			if (this.cfg.portalCompletable && !this.frameCouldWork(template, settings, Peek.position(piece), items)) {
				stage = Math.max(stage, 5);
				continue;
			}
			probes.add(new Probe(chunk, probe.getBoundingBox()));
		}
		mark = this.gen.lap(1, mark);
		if (probes.isEmpty()) return this.gen.drop(stage);
		int finishReach = this.cfg.spawnDistance + Worldgen.PORTAL_SLACK + 512 + 24;
		ChunkPos origin = this.search.get().find(state, (x, z) -> {
			for (Probe probe : probes) {
				if (Worldgen.chunkDistance(probe.chunk(), x, z) <= finishReach) return true;
			}
			return false;
		});
		mark = this.gen.lap(2, mark);
		if (origin == null) return this.gen.drop(2);
		int spawnX = origin.getMiddleBlockX();
		int spawnZ = origin.getMiddleBlockZ();
		ChunkGeneratorStructureState structures = Peek.bareState(state, overworld.generator().getBiomeSource(), seed, origin);
		boolean[] bastionStays = null;
		Climate.Sampler netherSampler = null;
		List<Candidate.Target> targets = new ArrayList<>();
		for (Probe found : probes) {
			ChunkPos chunk = found.chunk();
			BoundingBox probeBox = found.box();
			if (Worldgen.distance(probeBox, spawnX, spawnZ) > this.cfg.spawnDistance + Worldgen.SPAWN_SLACK + 8) {
				stage = Math.max(stage, 4);
				continue;
			}
			mark = this.gen.lap(6, mark);
			if (this.needBastion || this.needFortress) {
				if (bastionStays == null) {
					RandomState netherState = RandomState.createForGenerator(this.gen.noises, seed, this.gen.nether.generator(), this.gen.nether.height());
					netherSampler = netherState.createClimateSampler(SamplerContext.builder().enableCaches().build());
					bastionStays = new boolean[plan.complexes().size()];
					for (int i = 0; i < bastionStays.length; i++) {
						BlockPos stub = plan.complexes().get(i).bastionStub();
						if (stub == null) continue;
						Holder<Biome> biome = this.gen.nether.generator().getBiomeSource().createResolver(netherSampler)
							.getNoiseBiome(QuartPos.fromBlock(stub.getX()), QuartPos.fromBlock(stub.getY()), QuartPos.fromBlock(stub.getZ()));
						bastionStays[i] = this.bastion.value().biomes().contains(biome);
					}
					mark = this.gen.lap(4, mark);
				}
				BlockPos center = probeBox.getCenter();
				int ex = Math.floorDiv(center.getX(), 8);
				int ez = Math.floorDiv(center.getZ(), 8);
				if (!this.cfg.avoidBiomes.isEmpty()) {
					Holder<Biome> entryBiome = this.gen.nether.generator().getBiomeSource().createResolver(netherSampler).getNoiseBiome(QuartPos.fromBlock(ex), QuartPos.fromBlock(64), QuartPos.fromBlock(ez));
					if (entryBiome.unwrapKey().map(k -> this.cfg.avoidBiomes.contains(k.identifier())).orElse(false)) {
						stage = Math.max(stage, 8);
						continue;
					}
				}
				if (this.netherFits(plan.complexes(), bastionStays, ex, ez, 0) == null) {
					stage = Math.max(stage, 8);
					continue;
				}
			}
			StructureStart start = this.portals.value().tryGenerateStartInChunk(overworld.generator(), this.gen.registries, structures, chunk, SURFACE_BAND, this.gen.templates, Level.OVERWORLD, sampler);
			if (start != null && (start.getBoundingBox().minY() <= SURFACE_BAND.getMinY() + 16 || start.getBoundingBox().maxY() >= SURFACE_BAND.getMaxY() - 16)) {
				start = this.gen.generate(this.portals, overworld, structures, sampler, chunk);
			}
			mark = this.gen.lap(5, mark);
			if (start == null) continue;
			ResourceKey<Structure> key = this.gen.structures.getResourceKey(start.getStructure()).orElse(null);
			if (key == null || !SpawnType.RUINED_PORTAL.structures.contains(key)) continue;
			double distance = Worldgen.distance(start.getBoundingBox(), spawnX, spawnZ);
			if (distance > this.cfg.spawnDistance + Worldgen.SPAWN_SLACK) {
				stage = Math.max(stage, 4);
				continue;
			}
			Worldgen.PortalCheck portal = this.gen.portal(start, seed, this.cfg);
			mark = this.gen.lap(6, mark);
			if (portal.problem() != null) {
				stage = Math.max(stage, portal.stage());
				continue;
			}
			Fit nether = new Fit(Candidate.Nether.NONE, 0);
			if (this.needBastion || this.needFortress) {
				BlockPos center = start.getBoundingBox().getCenter();
				nether = this.netherFits(plan.complexes(), bastionStays, Math.floorDiv(center.getX(), 8), Math.floorDiv(center.getZ(), 8), 0);
				if (nether == null) {
					stage = Math.max(stage, 8);
					continue;
				}
			}
			targets.add(new Candidate.Target(SpawnType.RUINED_PORTAL, key, chunk, start.getBoundingBox(), portal.lootRolled(), nether.nether(), distance + nether.score()));
		}
		if (targets.isEmpty()) return this.gen.drop(stage);
		this.gen.funnel.incrementAndGet(10);
		double best = targets.stream().mapToDouble(Candidate.Target::score).min().orElse(0);
		return new Candidate(seed, List.copyOf(targets), Candidate.Nether.NONE, best);
	}
}
