package multi.filter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.phys.Vec3;

public final class Verifier {
	public static final int PENDING = 0, PASS = 1, FAIL = 2;
	private static final long TIMEOUT = 60_000_000_000L;

	private final Candidate candidate;
	private final FilterConfig cfg;
	private final Vec3 spawn;
	private final List<Candidate.Target> order;
	private final List<String> problems = new ArrayList<>();
	private int index = -1;
	private long since;
	public String result = "";
	public boolean mismatch;
	private String detail = "";

	public Verifier(Candidate candidate, FilterConfig cfg, Vec3 spawn) {
		this.candidate = candidate;
		this.cfg = cfg;
		this.spawn = spawn;
		this.order = candidate.targets().stream()
			.filter(t -> t.distance(spawn.x, spawn.z) <= cfg.spawnDistance)
			.sorted(Comparator.comparingDouble(Candidate.Target::score))
			.toList();
	}

	public int step(ServerLevel level) {
		if (this.candidate.targets().isEmpty()) return this.finish(level, this.candidate.nether().summary() + this.netherDetail(this.candidate.nether()), this.candidate.nether());
		if (this.order.isEmpty()) {
			double closest = this.candidate.targets().stream().mapToDouble(t -> t.distance(this.spawn.x, this.spawn.z)).min().orElse(0);
			this.result = "nothing within " + this.cfg.spawnDistance + " blocks of the real spawn, closest " + (int) closest;
			return FAIL;
		}
		if (this.index < 0) this.begin(level, 0);
		Candidate.Target target = this.order.get(this.index);
		if (!this.loaded(level, target.box())) {
			if (System.nanoTime() - this.since < TIMEOUT) return PENDING;
			this.problems.add(target.type().id() + " never finished loading");
			return this.next(level);
		}
		String problem = this.matches(level, target);
		if (problem != null) {
			this.mismatch = true;
			this.result = problem;
			return FAIL;
		}
		problem = this.evaluate(level, target);
		if (problem != null && target.predicted() && !problem.equals("portal is buried")) {
			this.mismatch = true;
			this.result = "portal loot was predicted to pass but the world says " + problem;
			return FAIL;
		}
		if (problem == null) {
			String nether = target.nether().summary();
			BlockPos at = target.box().getCenter();
			return this.finish(level, "score " + (int) target.score() + ", " + target.type().id() + " " + (int) target.distance(this.spawn.x, this.spawn.z) + " blocks from spawn at " + at.getX() + " " + at.getY() + " " + at.getZ() + (nether.isEmpty() ? "" : ", " + nether) + ", spawn " + (int) this.spawn.x + " " + (int) this.spawn.z + this.detail + this.netherDetail(target.nether()), target.nether());
		}
		this.problems.add(target.type().id() + ": " + problem);
		return this.next(level);
	}

	private int finish(ServerLevel level, String summary, Candidate.Nether wanted) {
		ServerLevel nether = level.getServer().getLevel(Level.NETHER);
		for (Candidate.Target target : wanted.structures()) {
			String problem = nether == null ? "no nether level" : this.matches(nether, target);
			if (problem != null) {
				this.mismatch = true;
				this.result = problem;
				return FAIL;
			}
		}
		this.result = summary;
		return PASS;
	}

	private String netherDetail(Candidate.Nether wanted) {
		StringBuilder out = new StringBuilder();
		for (Candidate.Target target : wanted.structures()) {
			BlockPos at = target.box().getCenter();
			out.append(", nether ").append(target.structure().identifier().getPath()).append(" at ").append(at.getX()).append(' ').append(at.getZ());
		}
		return out.toString();
	}

	private String matches(ServerLevel level, Candidate.Target target) {
		Structure structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(target.structure());
		ChunkAccess chunk = level.getChunkSource().getChunk(target.start().x(), target.start().z(), ChunkStatus.STRUCTURE_STARTS, true);
		StructureStart real = structure == null || chunk == null ? null : chunk.getStartForStructure(structure);
		if (real != null && !real.getPieces().isEmpty() && real.getBoundingBox().equals(target.box())) return null;
		return "engine predicted " + target.structure().identifier() + " at chunk " + target.start() + " " + target.box() + " but the world has " + (real == null || real.getPieces().isEmpty() ? "none" : real.getBoundingBox());
	}

	private int next(ServerLevel level) {
		if (this.index + 1 >= this.order.size()) {
			this.result = String.join("; ", this.problems);
			return FAIL;
		}
		this.begin(level, this.index + 1);
		return PENDING;
	}

	private void begin(ServerLevel level, int index) {
		this.index = index;
		this.since = System.nanoTime();
		BoundingBox box = this.order.get(index).box();
		ChunkPos center = ChunkPos.containing(box.getCenter());
		int radius = Math.max(
			Math.max(Math.abs((box.minX() >> 4) - center.x()), Math.abs((box.maxX() >> 4) - center.x())),
			Math.max(Math.abs((box.minZ() >> 4) - center.z()), Math.abs((box.maxZ() >> 4) - center.z()))
		);
		level.getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN, center, radius + 1);
	}

	private boolean loaded(ServerLevel level, BoundingBox box) {
		for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
			for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
				if (level.getChunkSource().getChunkNow(cx, cz) == null) return false;
			}
		}
		return true;
	}

	private String evaluate(ServerLevel level, Candidate.Target target) {
		SpawnType type = target.type();
		BoundingBox box = target.box();
		boolean smithOnly = type == SpawnType.VILLAGE && this.cfg.blacksmith;
		boolean smithChest = false;
		Map<Identifier, Integer> items = new HashMap<>();
		for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
			for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk == null) return "chunk unloaded during the check";
				for (BlockEntity entity : List.copyOf(chunk.getBlockEntities().values())) {
					if (!box.isInside(entity.getBlockPos()) || !(entity instanceof RandomizableContainer container) || container.getLootTable() == null) continue;
					String path = container.getLootTable().identifier().getPath();
					if (!path.startsWith(type.lootPrefix) || path.contains("cartographer") || path.contains("shipwreck_map")) continue;
					if (smithOnly) {
						if (!path.contains("weaponsmith")) continue;
						smithChest = true;
					}
					Loot.roll(level, container.getLootTable(), container.getLootTableSeed(), entity.getBlockPos(), entity instanceof Container sized ? sized.getContainerSize() : 27, items);
				}
			}
		}
		if (smithOnly && !smithChest) return "no blacksmith chest";
		this.detail = ", loot " + items;
		String lacking = Loot.missing(items, this.cfg.items.get(type));
		if (lacking != null) return lacking;
		return type == SpawnType.RUINED_PORTAL ? this.portal(level, box, items) : null;
	}

	private String portal(ServerLevel level, BoundingBox box, Map<Identifier, Integer> items) {
		if (this.cfg.portalLighter && !Loot.hasLighter(items)) return "no flint and steel or fire charge";
		if (!this.cfg.portalCompletable && this.cfg.portalBuried) return null;
		List<BlockPos> blocks = new ArrayList<>();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = box.minX(); x <= box.maxX(); x++) {
			for (int y = box.minY(); y <= box.maxY(); y++) {
				for (int z = box.minZ(); z <= box.maxZ(); z++) {
					if (cell(level.getBlockState(cursor.set(x, y, z))) != PortalFrame.OTHER) blocks.add(cursor.immutable());
				}
			}
		}
		PortalFrame frame = PortalFrame.read(blocks, pos -> cell(level.getBlockState(pos)));
		this.detail += ", frame missing " + frame.missing() + " crying " + frame.crying() + " readable " + frame.readable();
		if (this.cfg.portalCompletable) {
			String problem = frame.problem(items.getOrDefault(Loot.OBSIDIAN, 0));
			if (problem != null) return problem;
		}
		if (!this.cfg.portalBuried && frame.readable()) {
			int midU = (frame.minU() + frame.maxU()) / 2;
			int surface = frame.alongX() ? level.getHeight(Heightmap.Types.WORLD_SURFACE, midU, frame.plane()) : level.getHeight(Heightmap.Types.WORLD_SURFACE, frame.plane(), midU);
			if (surface - frame.maxY() > 4) return "portal is buried";
		}
		return null;
	}

	private static int cell(BlockState state) {
		return state.is(Blocks.OBSIDIAN) ? PortalFrame.OBSIDIAN : state.is(Blocks.CRYING_OBSIDIAN) ? PortalFrame.CRYING : PortalFrame.OTHER;
	}
}
