package multi;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import multi.filter.Candidate;
import multi.filter.Verifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.joml.Vector4fc;

public final class QueuedWorld {
	public static final int LOADING = 0, STARTING = 1, GENERATING = 2, READY = 3, FAILED = 4;

	public final WorldQueue queue;
	public final int slot;
	public final long seed;
	public final String levelId;
	public final Candidate candidate;
	private Verifier verifier;
	public final SwitchListener listener = new SwitchListener();
	public volatile int state = LOADING;
	public volatile float progress;
	public volatile boolean discarded;
	public volatile boolean adopted;
	public volatile Thread thread;
	public volatile IntegratedServer server;
	public boolean locked;
	public long lockOrder;
	private LevelStorageSource.LevelStorageAccess access;
	private WorldStem stem;
	private long[] pending;
	private int pendingCount;
	private int total;
	private boolean ticketed;
	private final Mesher mesher = new Mesher();
	private CompletableFuture<Vec3> spawnSearch;
	private LevelData.RespawnData respawn;
	private BlockPos origin;
	private int radius;
	private int prepare;
	boolean permit;
	private volatile boolean finished;
	private int reach;

	public QueuedWorld(WorldQueue queue, int slot, long seed, String levelId, Candidate candidate) {
		this.queue = queue;
		this.candidate = candidate;
		this.slot = slot;
		this.seed = seed;
		this.levelId = levelId;
	}

	public BlockPos origin() {
		return this.origin;
	}

	public boolean finished() {
		return this.finished;
	}

	public boolean busy() {
		return this.state == LOADING || this.state == STARTING || this.state == GENERATING;
	}

	public boolean playable() {
		return (this.state == GENERATING || this.state == READY) && this.server != null && !this.discarded;
	}

	public void start(Minecraft mc) {
		try {
			this.access = mc.getLevelSource().createAccess(this.levelId);
			PackRepository packs = ServerPacksSource.createPackRepository(this.access);
			LevelSettings settings = new LevelSettings(
				"multi", GameType.SURVIVAL, new LevelSettings.DifficultySettings(this.queue.config.difficulty, this.queue.config.hardcore, this.queue.config.hardcore), false, WorldDataConfiguration.DEFAULT
			);
			WorldOptions options = new WorldOptions(this.seed, true, false);
			WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packs, WorldDataConfiguration.DEFAULT, false, false);
			WorldLoader.InitConfig init = new WorldLoader.InitConfig(packConfig, Commands.CommandSelection.INTEGRATED, LevelBasedPermissionSet.GAMEMASTER);
			WorldLoader.<LevelDataAndDimensions.WorldDataAndGenSettings, WorldStem>load(init, context -> {
				WorldDimensions dimensions = WorldPresets.createNormalWorldDimensions(context.datapackWorldRegistries());
				WorldDimensions.Complete complete = dimensions.bake(context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM));
				return new WorldLoader.DataLoadOutput<>(
					new LevelDataAndDimensions.WorldDataAndGenSettings(new PrimaryLevelData(settings, complete.specialWorldProperty(), complete.lifecycle()), new WorldGenSettings(options, dimensions)),
					complete.dimensionsRegistryAccess()
				);
			}, WorldStem::new, Util.backgroundExecutor(), mc).whenCompleteAsync((loaded, error) -> this.loaded(mc, packs, loaded, error), mc);
		} catch (Exception e) {
			Multi.LOG.error("multi: could not create world {}", this.levelId, e);
			this.fail();
		}
	}

	private void loaded(Minecraft mc, PackRepository packs, WorldStem loaded, Throwable error) {
		if (error != null || loaded == null) {
			Multi.LOG.error("multi: could not load data for {}", this.levelId, error);
			this.fail();
			return;
		}
		this.stem = loaded;
		if (this.discarded) {
			this.closeUnstarted();
			return;
		}
		try {
			this.access.saveDataTag(loaded.worldDataAndGenSettings().data());
			this.state = STARTING;
			IntegratedServer created = MinecraftServer.spin(thread -> new IntegratedServer(thread, mc, this.access, packs, loaded, Optional.empty(), mc.services(), this.listener));
			this.queue.register(created, this);
			this.server = created;
			if (this.discarded) this.queue.stop(this);
		} catch (Throwable t) {
			Multi.LOG.error("multi: could not start server for {}", this.levelId, t);
			this.fail();
		}
	}

	private void fail() {
		this.state = FAILED;
		this.queue.release(this);
		this.closeUnstarted();
	}

	public void closeUnstarted() {
		WorldStem s = this.stem;
		LevelStorageSource.LevelStorageAccess a = this.access;
		this.stem = null;
		this.access = null;
		if (this.server != null) return;
		this.queue.closer.execute(() -> {
			if (s != null) s.close();
			if (a != null) a.safeClose();
			this.queue.delete(this.levelId);
		});
	}

	public void wake() {
		Thread t = this.thread;
		if (t != null) LockSupport.unpark(t);
	}

	public void serverTick(IntegratedServer running) {
		this.thread = Thread.currentThread();
		if (this.adopted || this.discarded) return;
		ServerLevel level = running.overworld();
		if (level == null) return;
		if (this.radius == 0) {
			int view = Math.max(2, Math.min(32, Minecraft.getInstance().options.getEffectiveRenderDistance()));
			this.prepare = this.queue.config.radius > 0 ? this.queue.config.radius : view;
			this.radius = Math.min(this.prepare, view);
		}
		int radius = this.radius;
		if (this.spawnSearch == null) {
			this.respawn = running.getRespawnData();
			this.spawnSearch = PlayerSpawnFinder.findSpawn(level, this.respawn.pos());
		}
		if (!this.ticketed && this.spawnSearch.isDone() && this.queue.acquire(this)) {
			Vec3 spawn = this.spawnSearch.join();
			if (this.candidate != null && this.queue.finder != null) {
				if (this.verifier == null) this.verifier = new Verifier(this.candidate, this.queue.finder.config, spawn);
				int verdict = this.verifier.step(level);
				if (verdict == Verifier.PENDING) {
					while (!this.discarded && !this.adopted && !this.queue.allowBackground) LockSupport.parkNanos(this, 1_000_000_000L);
					return;
				}
				this.queue.finder.verified(this.candidate, verdict == Verifier.PASS, this.verifier.mismatch, this.verifier.result);
				if (verdict == Verifier.FAIL) {
					this.queue.reject(this);
					return;
				}
			}
			this.ticketed = true;
			this.queue.putSpawn(running, spawn);
			this.origin = BlockPos.containing(spawn);
			ChunkPos center = ChunkPos.containing(this.origin);
			this.reach = Math.min(radius, 3);
			level.getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN, center, this.reach);
			int side = radius * 2 + 1;
			this.pending = new long[side * side];
			this.total = side * side;
			int n = 0;
			for (int ring = 0; ring <= radius; ring++) {
				for (int dz = -ring; dz <= ring; dz++) {
					for (int dx = -ring; dx <= ring; dx++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) == ring) this.pending[n++] = ChunkPos.pack(center.x() + dx, center.z() + dz);
					}
				}
			}
			this.pendingCount = n;
			this.state = GENERATING;
			synchronized (this.queue.slotLock(this.slot)) {
				if (this.queue.owns(this)) {
					this.mesher.eye((float) (spawn.x - this.origin.getX()), (float) (spawn.y - this.origin.getY()) + 1.62f, (float) (spawn.z - this.origin.getZ()));
					Native.slotBegin(
						this.slot, (float) (spawn.x - this.origin.getX()), (float) (spawn.y - this.origin.getY()) + 1.62f, (float) (spawn.z - this.origin.getZ()),
						this.respawn.yaw(), this.respawn.pitch(), radius * 16f
					);
					Native.slotEnv(this.slot, this.env(level, spawn));
				}
			}
		}
		if (this.ticketed && this.pendingCount > 0) {
			int kept = 0;
			boolean inside = true;
			ChunkPos middle = ChunkPos.containing(this.origin);
			for (int i = 0; i < this.pendingCount; i++) {
				long key = this.pending[i];
				int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk == null && Math.max(Math.abs(cx - middle.x()), Math.abs(cz - middle.z())) <= this.reach) inside = false;
				if (chunk == null || !this.neighbours(level, cx, cz)) {
					this.pending[kept++] = key;
					continue;
				}
				this.mesher.build(level, chunk, this.origin);
				int[] data = this.mesher.merged();
				synchronized (this.queue.slotLock(this.slot)) {
					if (this.queue.owns(this)) Native.slotMesh(this.slot, data, this.mesher.opaqueQuads, this.mesher.transQuads, (cx << 4) - this.origin.getX(), (cz << 4) - this.origin.getZ());
				}
			}
			this.pendingCount = kept;
			this.progress = 1f - (float) kept / this.total;
			if (inside && this.reach < radius) {
				this.reach = Math.min(radius, this.reach + 2);
				level.getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN, middle, this.reach);
			}
			if (kept == 0) {
				this.state = READY;
				this.queue.release(this);
			}
		}
		if (this.state == READY && !this.finished && this.queue.allowBackground && !this.discarded && !this.adopted) {
			if (!this.queue.acquireFinish(this)) {
				LockSupport.parkNanos(this, 50_000_000L);
				return;
			}
			int target = Math.min(35, Math.max(this.prepare, radius + 3));
			ChunkPos middle = ChunkPos.containing(this.origin);
			boolean all = true;
			for (int dz = -this.reach; dz <= this.reach && all; dz++) {
				for (int dx = -this.reach; dx <= this.reach; dx++) {
					if (level.getChunkSource().getChunkNow(middle.x() + dx, middle.z() + dz) == null) {
						all = false;
						break;
					}
				}
			}
			if (all && this.reach < target) {
				this.reach = Math.min(target, this.reach + 2);
				level.getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN, middle, this.reach);
			} else if (all) {
				this.finished = true;
				this.queue.release(this);
				if (Multi.AUTOTEST) Multi.LOG.info("multi autotest: slot {} fully pregenerated to radius {}", this.slot, target);
			}
			return;
		}
		while (!this.discarded && !this.adopted && (this.state == READY || !this.queue.allowBackground)) {
			LockSupport.parkNanos(this, 1_000_000_000L);
		}
	}

	private float[] env(ServerLevel level, Vec3 spawn) {
		Minecraft mc = Minecraft.getInstance();
		float distance = mc.options.getEffectiveRenderDistance() * 16f;
		float span = Math.clamp(distance / 10f, 4f, 64f);
		float[] env = {0.47f, 0.65f, 1f, 0.75f, 0.85f, 1f, 0f, 0f, 192.33f, 1f, 1f, 1f, 0.8f, 0f, 1024f, distance - span, distance, distance, 2048f, 0f};
		env[19] = switch (mc.options.getCloudStatus()) {
			case OFF -> 0f;
			case FAST -> 1f;
			case FANCY -> 2f;
		};
		try {
			Vec3 eye = spawn.add(0, 1.62, 0);
			Vector3fc sky = level.environmentAttributes().getValue(EnvironmentAttributes.SKY_COLOR, eye, null);
			Vector3fc fog = level.environmentAttributes().getValue(EnvironmentAttributes.FOG_COLOR, eye, null);
			Vector4fc cloud = level.environmentAttributes().getValue(EnvironmentAttributes.CLOUD_COLOR, eye, null);
			float height = level.environmentAttributes().getValue(EnvironmentAttributes.CLOUD_HEIGHT, eye, null);
			if (sky.x() + sky.y() + sky.z() > 0.01f) {
				env[0] = sky.x();
				env[1] = sky.y();
				env[2] = sky.z();
			}
			if (fog.x() + fog.y() + fog.z() > 0.01f) {
				env[3] = fog.x();
				env[4] = fog.y();
				env[5] = fog.z();
			}
			env[8] = height - this.origin.getY();
			env[9] = cloud.x();
			env[10] = cloud.y();
			env[11] = cloud.z();
			env[12] = cloud.w();
			var attributes = level.environmentAttributes();
			env[13] = attributes.getValue(EnvironmentAttributes.FOG_START_DISTANCE, eye, null);
			env[14] = attributes.getValue(EnvironmentAttributes.FOG_END_DISTANCE, eye, null);
			env[17] = Math.min(distance, attributes.getValue(EnvironmentAttributes.SKY_FOG_END_DISTANCE, eye, null));
			env[18] = Math.min(mc.options.cloudRange().get() * 16f, attributes.getValue(EnvironmentAttributes.CLOUD_FOG_END_DISTANCE, eye, null));
			this.mesher.light(
				attributes.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, eye, null), 1.4f, attributes.getValue(EnvironmentAttributes.BLOCK_LIGHT_TINT, eye, null),
				attributes.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, eye, null), attributes.getValue(EnvironmentAttributes.AMBIENT_LIGHT_COLOR, eye, null),
				mc.options.gamma().get().floatValue()
			);
		} catch (RuntimeException e) {
			Multi.LOG.warn("multi: environment lookup failed", e);
		}
		double wrap = 256 * 12.0;
		double cx = this.origin.getX() + (level.getGameTime() % (256 * 400L)) * 0.03, cz = this.origin.getZ() + 3.96;
		env[6] = (float) (cx - Math.floor(cx / wrap) * wrap);
		env[7] = (float) (cz - Math.floor(cz / wrap) * wrap);
		return env;
	}

	private boolean neighbours(ServerLevel level, int cx, int cz) {
		int radius = this.radius;
		ChunkPos center = ChunkPos.containing(this.origin);
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if (dx == 0 && dz == 0) continue;
				int nx = cx + dx, nz = cz + dz;
				if (Math.abs(nx - center.x()) > radius || Math.abs(nz - center.z()) > radius) continue;
				if (level.getChunkSource().getChunkNow(nx, nz) == null) return false;
			}
		}
		return true;
	}
}
