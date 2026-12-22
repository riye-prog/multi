package multi;

import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import multi.filter.Candidate;
import multi.filter.SeedFinder;
import multi.mixin.MinecraftAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.client.multiplayer.chat.report.ReportEnvironment;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.Connection;
import net.minecraft.network.ServerConnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.FileUtil;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelStorageSource;

public final class WorldQueue {
	public final Config config;
	public final ExecutorService closer;
	public volatile boolean allowBackground = true;
	public SeedFinder finder;
	private final Path pendingFile;
	private final QueuedWorld[] slots;
	private final Object[] slotLocks;
	private final ConcurrentHashMap<MinecraftServer, QueuedWorld> byServer = new ConcurrentHashMap<>();
	private final List<String> unplayed = new ArrayList<>();
	private Minecraft client;
	private QueuedWorld joining;
	private Handoff handoff;
	private long lockSeq;
	private boolean wallOpen;
	private boolean closed;

	public WorldQueue(Config config, Path pendingFile) {
		this.config = config;
		this.pendingFile = pendingFile;
		this.slots = new QueuedWorld[config.worlds];
		this.slotLocks = new Object[config.worlds];
		for (int i = 0; i < this.slotLocks.length; i++) this.slotLocks[i] = new Object();
		this.closer = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "multi-closer");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
	}

	public int size() {
		return this.slots.length;
	}

	public QueuedWorld get(int slot) {
		return slot >= 0 && slot < this.slots.length ? this.slots[slot] : null;
	}

	public Object slotLock(int slot) {
		return this.slotLocks[slot];
	}

	public boolean owns(QueuedWorld world) {
		return this.slots[world.slot] == world && !world.discarded;
	}

	public boolean joining() {
		return this.joining != null;
	}

	public void register(MinecraftServer server, QueuedWorld world) {
		this.byServer.put(server, world);
	}

	private final ConcurrentHashMap<MinecraftServer, net.minecraft.world.phys.Vec3> spawns = new ConcurrentHashMap<>();

	public void putSpawn(MinecraftServer server, net.minecraft.world.phys.Vec3 spawn) {
		this.spawns.put(server, spawn);
	}

	public net.minecraft.world.phys.Vec3 takeSpawn(MinecraftServer server) {
		return this.spawns.isEmpty() ? null : this.spawns.remove(server);
	}

	private int seeded;
	private int generating;
	private final Object permits = new Object();

	public boolean acquire(QueuedWorld world) {
		synchronized (this.permits) {
			if (world.permit) return true;
			if (this.generating >= this.config.parallel) return false;
			this.generating++;
			world.permit = true;
			return true;
		}
	}

	public boolean acquireFinish(QueuedWorld world) {
		for (QueuedWorld other : this.slots) {
			if (other != null && other != world && other.busy()) {
				this.release(world);
				return false;
			}
		}
		return this.acquire(world);
	}

	public void release(QueuedWorld world) {
		synchronized (this.permits) {
			if (!world.permit) return;
			world.permit = false;
			this.generating--;
		}
	}

	private QueuedWorld create(int slot, String id) {
		String forced = System.getProperty("multi.autotest.seeds");
		if (forced != null) {
			String[] parts = forced.split(",");
			if (this.seeded < parts.length) return new QueuedWorld(this, slot, Long.parseLong(parts[this.seeded++].trim()), id, null);
		}
		if (this.finder != null && !this.finder.failed()) {
			Candidate candidate = this.finder.poll();
			return candidate == null ? null : new QueuedWorld(this, slot, candidate.seed(), id, candidate);
		}
		return new QueuedWorld(this, slot, WorldOptions.randomSeed(), id, null);
	}

	public void reject(QueuedWorld world) {
		world.state = QueuedWorld.FAILED;
		this.stop(world);
	}

	public QueuedWorld find(MinecraftServer server) {
		return this.byServer.isEmpty() ? null : this.byServer.get(server);
	}

	public void cleanLeftovers(Minecraft mc) {
		this.client = mc;
		if (this.finder != null) this.finder.start(mc);
		List<String> stale = new ArrayList<>();
		try {
			if (Files.exists(this.pendingFile)) stale.addAll(Files.readAllLines(this.pendingFile));
			Files.deleteIfExists(this.pendingFile);
		} catch (Exception e) {
			Multi.LOG.warn("multi: could not read {}", this.pendingFile, e);
		}
		for (String id : stale) {
			if (id.startsWith("multi-")) this.closer.execute(() -> this.delete(id));
		}
	}

	private void writePending() {
		List<String> ids;
		synchronized (this.unplayed) {
			ids = new ArrayList<>(this.unplayed);
		}
		Runnable write = () -> {
			try {
				Files.write(this.pendingFile, ids);
			} catch (Exception e) {
				Multi.LOG.warn("multi: could not write {}", this.pendingFile, e);
			}
		};
		if (this.closer.isShutdown()) write.run();
		else this.closer.execute(write);
	}

	private void track(String id, boolean add) {
		synchronized (this.unplayed) {
			if (add) this.unplayed.add(id);
			else this.unplayed.remove(id);
		}
		this.writePending();
	}

	public void delete(String levelId) {
		Minecraft mc = this.client;
		if (mc == null || !levelId.startsWith("multi-")) return;
		LevelStorageSource source = mc.getLevelSource();
		if (!Files.isDirectory(source.getLevelPath(levelId))) return;
		try (LevelStorageSource.LevelStorageAccess access = source.createAccess(levelId)) {
			access.deleteLevel();
		} catch (Exception e) {
			Multi.LOG.warn("multi: could not delete {}", levelId, e);
		}
	}

	public void tick(Minecraft mc) {
		this.client = mc;
		if (this.closed) return;
		boolean inWorld = mc.level != null || this.joining != null;
		boolean allow = !inWorld || this.config.generateWhilePlaying;
		if (allow != this.allowBackground) {
			this.allowBackground = allow;
			if (allow) this.wakeAll();
			if (allow && this.finder != null) this.finder.wakeAll();
		}
		if (allow) this.fill(mc);
		Atlas.sync(mc);
		Skin.sync(mc, Atlas.current());
		Native.fov(mc.options.fov().get());
		this.push();
		if (this.handoff != null) this.watchJoin(mc);
	}

	private void wakeAll() {
		for (QueuedWorld w : this.slots) {
			if (w != null) w.wake();
		}
	}

	private void fill(Minecraft mc) {
		int busy = 0;
		for (int i = 0; i < this.slots.length && busy < 1; i++) {
			QueuedWorld w = this.slots[i];
			if (w != null && w.state == QueuedWorld.FAILED) {
				this.slots[i] = null;
				w = null;
			}
			if (w != null || this.held(i)) continue;
			String id;
			try {
				id = FileUtil.findAvailableName(mc.getLevelSource().getBaseDir(), "multi-" + Long.toString(System.currentTimeMillis(), 36) + "-" + i, "");
			} catch (Exception e) {
				Multi.LOG.error("multi: could not pick a world folder", e);
				return;
			}
			QueuedWorld created = this.create(i, id);
			if (created == null) return;
			this.slots[i] = created;
			this.track(id, true);
			created.start(mc);
			busy++;
		}
	}

	private boolean held(int slot) {
		return this.handoff != null && this.handoff.world.slot == slot;
	}

	private void push() {
		if (!Native.ready()) return;
		for (int i = 0; i < this.slots.length; i++) {
			if (this.held(i)) continue;
			QueuedWorld w = this.slots[i];
			if (w == null || w.state == QueuedWorld.FAILED) {
				Native.slotState(i, this.wallOpen ? 1 : 0, 0f, 0);
				continue;
			}
			int state = w.state == QueuedWorld.READY ? 2 : 1;
			if (w.locked) state = 3;
			Native.slotState(i, state, w.state == QueuedWorld.READY ? 1f : w.progress, w.locked ? this.lockRank(w) : 0);
		}
	}

	public int lockRank(QueuedWorld world) {
		int rank = 1;
		for (QueuedWorld w : this.slots) {
			if (w != null && w != world && w.locked && w.lockOrder < world.lockOrder) rank++;
		}
		return rank;
	}

	public void wallOpened() {
		this.wallOpen = true;
		this.dropHandoff();
		if (Native.ready()) Native.attach(Multi.nsWindow(Minecraft.getInstance().getWindow()));
		Native.show(this.slots.length);
		this.push();
	}

	public void wallClosed() {
		this.wallOpen = false;
		if (this.joining == null) Native.hide(true);
	}

	public void toggleLock(QueuedWorld world) {
		if (world == null) return;
		world.locked = !world.locked;
		if (world.locked) world.lockOrder = ++this.lockSeq;
		Native.sound(world.locked ? 1 : 2, pitch(world.slot), 0f);
		this.push();
	}

	public static float pitch(int slot) {
		int[] scale = {0, 2, 4, 7, 9, 12, 14, 16};
		return scale[Math.floorMod(slot, scale.length)] - 5f + (float) (Math.random() - 0.5) * 0.3f;
	}

	public void discard(int slot, float delay) {
		QueuedWorld w = this.slots[slot];
		if (w == null) return;
		this.slots[slot] = null;
		synchronized (this.slotLocks[slot]) {
			w.discarded = true;
			Native.slotClear(slot, delay);
		}
		this.stop(w);
	}

	public void stop(QueuedWorld world) {
		world.discarded = true;
		this.release(world);
		IntegratedServer server = world.server;
		if (server == null) return;
		this.byServer.remove(server);
		this.spawns.remove(server);
		world.wake();
		this.closer.execute(() -> {
			this.halt(server);
			this.delete(world.levelId);
			this.track(world.levelId, false);
		});
	}

	private void halt(IntegratedServer server) {
		try {
			if (!server.isShutdown()) server.halt(false);
			server.getRunningThread().join(30000L);
		} catch (Throwable t) {
			Multi.LOG.warn("multi: server did not stop cleanly", t);
		}
	}

	public void resetAll() {
		int n = 0;
		for (int i = 0; i < this.slots.length; i++) {
			QueuedWorld w = this.slots[i];
			if (w == null || w.locked) continue;
			float delay = n * 0.035f;
			this.discard(i, delay + 0.12f);
			Native.sound(3, pitch(i) + 5f, delay);
			n++;
		}
	}

	public void play(Minecraft mc, QueuedWorld world) {
		if (world == null || !world.playable() || this.joining != null) return;
		this.slots[world.slot] = null;
		this.joining = world;
		this.allowBackground = this.config.generateWhilePlaying;
		this.track(world.levelId, false);
		WallScreen.fit(mc.getWindow());
		Native.select(world.slot);
		if (this.handoff != null) Native.slotClear(this.handoff.world.slot, 0f);
		this.handoff = new Handoff(world);
		Native.sound(0, pitch(world.slot), 0f);
		if (mc.level != null || mc.getSingleplayerServer() != null) this.leave(mc, new GenericMessageScreen(Component.empty()));
		this.adopt(mc, world);
	}

	private void adopt(Minecraft mc, QueuedWorld world) {
		IntegratedServer server = world.server;
		MinecraftAccess access = (MinecraftAccess) mc;
		world.adopted = true;
		this.release(world);
		this.byServer.remove(server);
		world.wake();
		LevelLoadTracker tracker = new LevelLoadTracker(0L);
		mc.gui.setScreen(new LevelLoadingScreen(tracker, LevelLoadingScreen.Reason.OTHER));
		world.listener.delegate = tracker;
		access.multi$setSingleplayerServer(server);
		tracker.setServerChunkStatusView(server.createChunkLoadStatusView(8));
		access.multi$setLocalServer(true);
		mc.updateReportEnvironment(ReportEnvironment.local());
		SocketAddress address = server.getConnection().startMemoryChannel();
		Connection connection = Connection.connectToLocalServer(address);
		connection.initiateServerboundPlayConnection(
			ServerConnectionDetails.local(address), new ClientHandshakePacketListenerImpl(connection, mc, null, null, true, Duration.ZERO, status -> {}, tracker, null)
		);
		connection.send(new ServerboundHelloPacket(mc.getUser().getName(), mc.getUser().getProfileId()));
		access.multi$setPendingConnection(connection);
	}

	private void watchJoin(Minecraft mc) {
		if (this.joining != null && this.handoff.ready(mc)) this.reveal();
		if (this.joining == null && this.handoff.faded()) this.dropHandoff();
	}

	private void reveal() {
		this.joining = null;
		this.wallOpen = false;
		this.handoff.reveal();
		Native.hide(true);
	}

	private void dropHandoff() {
		if (this.handoff == null || this.joining != null) return;
		int slot = this.handoff.world.slot;
		this.handoff = null;
		Native.slotClear(slot, 0f);
	}

	public void frame() {
		if (this.handoff != null) this.handoff.frame(this.client);
	}

	public boolean finishJoining() {
		if (this.joining == null) return true;
		if (!this.handoff.entered()) return false;
		this.reveal();
		return true;
	}

	private void leave(Minecraft mc, Screen next) {
		IntegratedServer old = mc.getSingleplayerServer();
		if (mc.level != null) mc.level.disconnect(ClientLevel.DEFAULT_QUIT_MESSAGE);
		if (old != null) ((MinecraftAccess) mc).multi$setSingleplayerServer(null);
		mc.disconnect(next, false);
		if (old != null) {
			String folder = this.folderOf(old);
			String id = folder.startsWith("multi-") ? folder : null;
			this.closer.execute(() -> {
				this.halt(old);
				if (this.config.deleteAbandoned && id != null) this.delete(id);
			});
		}
	}

	private String folderOf(IntegratedServer server) {
		return ((multi.mixin.ServerAccess) server).multi$storage().getLevelId();
	}

	public void leaveToWall(Minecraft mc) {
		if (mc.getSingleplayerServer() == null) return;
		this.leave(mc, new WallScreen());
	}

	public void reset(Minecraft mc) {
		if (mc.getSingleplayerServer() == null) return;
		QueuedWorld next = null;
		for (QueuedWorld w : this.slots) {
			if (w != null && w.locked && w.playable() && (next == null || w.lockOrder < next.lockOrder)) next = w;
		}
		if (next != null) this.play(mc, next);
		else this.leave(mc, new WallScreen());
	}

	public void shutdown() {
		if (this.closed) return;
		this.closed = true;
		for (int i = 0; i < this.slots.length; i++) {
			QueuedWorld w = this.slots[i];
			if (w == null) continue;
			this.slots[i] = null;
			w.discarded = true;
			if (w.server != null) this.stop(w);
		}
		if (this.finder != null) this.finder.stop();
		this.closer.shutdown();
		try {
			this.closer.awaitTermination(20, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
