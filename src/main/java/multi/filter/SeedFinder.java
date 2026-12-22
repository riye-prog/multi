package multi.filter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import multi.Multi;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.levelgen.WorldOptions;

public final class SeedFinder {
	public final FilterConfig config;
	private static final Comparator<Candidate> BEST_FIRST = Comparator.comparingDouble(Candidate::score);
	private static final long KEEP_IMPROVING = 60_000_000_000L;
	private final PriorityQueue<Candidate> pool = new PriorityQueue<>(BEST_FIRST);
	private final int capacity;
	private volatile long lastImproved;
	private final List<Thread> threads = new ArrayList<>();
	private final AtomicLong tested = new AtomicLong();
	private final AtomicLong passed = new AtomicLong();
	private final AtomicLong rejected = new AtomicLong();
	private final AtomicLong verified = new AtomicLong();
	private final BooleanSupplier allowed;
	private volatile Worldgen worldgen;
	private volatile boolean failed;
	private volatile boolean stopped;
	private long started;
	private long lastReport;

	private final java.nio.file.Path bankFile;
	private final java.nio.file.Path usedFile;
	private final java.util.concurrent.ConcurrentLinkedQueue<Long> banked = new java.util.concurrent.ConcurrentLinkedQueue<>();

	public SeedFinder(FilterConfig config, int buffer, BooleanSupplier allowed, java.nio.file.Path configDir) {
		this.bankFile = configDir.resolve("multi-seeds.txt");
		this.usedFile = configDir.resolve("multi-seeds-used.txt");
		this.config = config;
		this.capacity = Math.max(8, buffer * 2);
		this.allowed = allowed;
	}

	public void start(Minecraft mc) {
		if (this.started != 0L) return;
		this.started = System.nanoTime();
		this.loadBank();
		Multi.LOG.info(
			"multi filter: on, spawn {} within {} blocks, nether {}", this.config.spawns.stream().map(SpawnType::id).toList(), this.config.spawnDistance, this.config.nether
		);
		Worldgen.load(mc, mc.gameDirectory.toPath(), mc.getFixerUpper()).whenComplete((loaded, error) -> {
			if (error != null || loaded == null) {
				this.failed = true;
				Multi.LOG.error("multi filter: could not load world generation data, filter is off", error);
				return;
			}
			if (this.stopped) {
				loaded.close();
				return;
			}
			this.worldgen = loaded;
			this.fast = loaded.fastFilter(this.config, SPAWN_RANGE);
			if (this.fast == null) Multi.LOG.warn("multi filter: fast structure math unavailable, using the slow path only");
			Thread checks = new Thread(() -> this.diagnostics(loaded), "multi-filter-diagnostics");
			checks.setDaemon(true);
			checks.start();
			for (int i = 0; i < this.config.threads; i++) {
				Thread thread = new Thread(this::run, "multi-filter-" + i);
				thread.setDaemon(true);
				thread.setPriority(Thread.MIN_PRIORITY);
				this.threads.add(thread);
				thread.start();
			}
		});
	}

	private void loadBank() {
		if (!java.nio.file.Files.exists(this.bankFile)) return;
		try {
			java.util.Set<Long> used = new java.util.HashSet<>();
			if (java.nio.file.Files.exists(this.usedFile)) {
				for (String line : java.nio.file.Files.readAllLines(this.usedFile)) {
					if (!line.isBlank()) used.add(Long.parseLong(line.trim()));
				}
			}
			record Entry(long seed, int score) {
			}
			List<Entry> entries = new ArrayList<>();
			java.util.Set<Long> seen = new java.util.HashSet<>();
			for (String line : java.nio.file.Files.readAllLines(this.bankFile)) {
				String[] parts = line.split("\t");
				if (parts.length < 2) continue;
				try {
					long seed = Long.parseLong(parts[0].trim());
					if (!used.contains(seed) && seen.add(seed)) entries.add(new Entry(seed, Integer.parseInt(parts[1].trim())));
				} catch (NumberFormatException ignored) {
				}
			}
			entries.sort(Comparator.comparingInt(Entry::score));
			for (Entry entry : entries) this.banked.add(entry.seed());
			Multi.LOG.info("multi filter: {} banked seeds left in {}", this.banked.size(), this.bankFile);
		} catch (Exception e) {
			Multi.LOG.warn("multi filter: could not read {}", this.bankFile, e);
		}
	}

	private void markUsed(long seed) {
		synchronized (this.usedFile) {
			try {
				java.nio.file.Files.writeString(this.usedFile, seed + System.lineSeparator(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
			} catch (java.io.IOException e) {
				Multi.LOG.warn("multi filter: could not write {}", this.usedFile, e);
			}
		}
	}

	public boolean failed() {
		return this.failed;
	}

	public Candidate poll() {
		Candidate next = null;
		synchronized (this.pool) {
			for (Candidate candidate : this.pool) {
				if (next == null || candidate.score() < next.score()) next = candidate;
			}
			if (next != null) this.pool.remove(next);
		}
		if (next != null) this.wakeAll();
		return next;
	}

	private boolean keep(Candidate candidate) {
		synchronized (this.pool) {
			if (this.pool.size() >= this.capacity) {
				Candidate worst = this.pool.stream().max(BEST_FIRST).orElseThrow();
				if (candidate.score() >= worst.score()) return false;
				this.pool.remove(worst);
			}
			this.pool.add(candidate);
			this.lastImproved = System.nanoTime();
			return true;
		}
	}

	private boolean full() {
		synchronized (this.pool) {
			return this.pool.size() >= this.capacity;
		}
	}

	private boolean settled() {
		synchronized (this.pool) {
			return this.pool.size() >= this.capacity && System.nanoTime() - this.lastImproved > KEEP_IMPROVING;
		}
	}

	public void wakeAll() {
		for (Thread thread : this.threads) LockSupport.unpark(thread);
	}

	public void verified(Candidate candidate, boolean ok, boolean mismatch, String why) {
		if (mismatch) {
			this.rejected.incrementAndGet();
			Multi.LOG.warn("multi filter: seed {} does not match the real world, {}", candidate.seed(), why);
		} else if (ok) {
			this.verified.incrementAndGet();
			Multi.LOG.info("multi filter: seed {} passed, {}", candidate.seed(), why);
		} else {
			this.rejected.incrementAndGet();
			Multi.LOG.info("multi filter: seed {} rejected in world check, {}", candidate.seed(), why);
		}
	}

	private static final java.util.Queue<Long> PROBES = new java.util.concurrent.ConcurrentLinkedQueue<>(
		java.util.Arrays.stream(System.getProperty("multi.filter.probe", "").split(",")).filter(s -> !s.isBlank()).map(s -> Long.parseLong(s.trim())).toList()
	);

	private static final int UPPER_TRIES = Integer.getInteger("multi.filter.uppers", 64);
	private static final int SPAWN_RANGE = Integer.getInteger("multi.filter.spawnrange", Worldgen.ASSUMED_SPAWN_RANGE);
	private static final boolean AUDIT = Boolean.getBoolean("multi.filter.audit");
	private final AtomicLong structureSeeds = new AtomicLong();
	private final AtomicLong structurePassed = new AtomicLong();
	private final AtomicLong auditMissed = new AtomicLong();
	private final AtomicLong auditCaught = new AtomicLong();
	private volatile FastFilter fast;

	private void run() {
		Worldgen gen = this.worldgen;
		StructureMath math = new StructureMath();
		SplittableRandom random = new SplittableRandom();
		long structureSeed = 0L;
		int uppersLeft = 0;
		while (!this.stopped) {
			if (!this.allowed.getAsBoolean() || this.settled()) {
				LockSupport.parkNanos(this, 250_000_000L);
				continue;
			}
			FastFilter fast = this.fast;
			Long probe = PROBES.poll();
			if (probe == null && !this.banked.isEmpty() && this.full()) {
				LockSupport.parkNanos(this, 250_000_000L);
				continue;
			}
			Long fromBank = probe == null ? this.banked.poll() : null;
			long seed;
			if (probe != null) {
				seed = probe;
			} else if (fromBank != null) {
				seed = fromBank;
				this.markUsed(seed);
			} else if (fast == null || AUDIT) {
				seed = random.nextLong();
			} else {
				if (uppersLeft == 0) {
					long scanned = 0;
					do {
						structureSeed = random.nextLong() & StructureMath.MASK48;
						scanned++;
					} while (!fast.test(structureSeed, math) && !this.stopped && scanned < 50_000_000L);
					this.structureSeeds.addAndGet(scanned);
					this.structurePassed.incrementAndGet();
					uppersLeft = UPPER_TRIES;
				}
				uppersLeft--;
				seed = ((long) random.nextInt(1 << 16) << 48) | structureSeed;
			}
			Candidate candidate;
			try {
				candidate = gen.check(seed, this.config);
			} catch (Throwable t) {
				Multi.LOG.warn("multi filter: seed {} failed to check", seed, t);
				continue;
			}
			if (probe != null) Multi.LOG.info("multi filter: probe seed {} {}", seed, candidate == null ? "fails the structure check" : "passes the structure check: " + candidate);
			if (AUDIT && fast != null && !fast.test(seed & StructureMath.MASK48, math)) {
				if (candidate != null) {
					this.auditMissed.incrementAndGet();
					Multi.LOG.warn("multi filter: audit, fast math would have thrown away seed {} which passes", seed);
				} else {
					this.auditCaught.incrementAndGet();
				}
			}
			long count = this.tested.incrementAndGet();
			if (candidate != null) {
				this.passed.incrementAndGet();
				this.keep(candidate);
				uppersLeft = 0;
			}
			this.report(count);
		}
	}

	private void diagnostics(Worldgen gen) {
		int spawnSamples = Integer.getInteger("multi.filter.spawnstats", 0);
		if (spawnSamples > 0) {
			double[] distances = new double[spawnSamples];
			long begin = System.nanoTime();
			for (int i = 0; i < spawnSamples && !this.stopped; i++) distances[i] = gen.originDistance(WorldOptions.randomSeed());
			double millis = (System.nanoTime() - begin) / 1e6 / spawnSamples;
			java.util.Arrays.sort(distances);
			Multi.LOG.info(
				"multi filter: spawn distance from 0,0 over {} seeds: p50 {} p90 {} p95 {} p99 {} max {}, {} ms a seed",
				spawnSamples, (int) distances[spawnSamples / 2], (int) distances[spawnSamples * 9 / 10], (int) distances[spawnSamples * 95 / 100],
				(int) distances[spawnSamples * 99 / 100], (int) distances[spawnSamples - 1], String.format("%.2f", millis)
			);
		}
		int testSeeds = Integer.getInteger("multi.filter.selftest", 0);
		if (testSeeds > 0) {
			StructureMath math = new StructureMath();
			int[] total = new int[5];
			List<net.minecraft.resources.ResourceKey<net.minecraft.world.level.levelgen.structure.StructureSet>> sets = java.util.Arrays.stream(SpawnType.values()).map(type -> type.set).distinct().toList();
			for (int i = 0; i < testSeeds && !this.stopped; i++) {
				int[] tally = gen.selfTest(WorldOptions.randomSeed(), math, sets);
				for (int k = 0; k < 5; k++) total[k] += tally[k];
			}
			Multi.LOG.info(
				"multi filter: self test over {} seeds, placements {} wrong {}, nether starts {} bastion-to-fortress {} wrong bastion {}",
				testSeeds, total[0], total[1], total[2], total[3], total[4]
			);
		}
		if (System.getProperty("multi.filter.speedtest") != null && this.fast != null) {
			StructureMath math = new StructureMath();
			SplittableRandom random = new SplittableRandom();
			long passing = 0;
			long begin = System.nanoTime();
			int rounds = 20_000_000;
			for (int i = 0; i < rounds; i++) if (this.fast.test(random.nextLong() & StructureMath.MASK48, math)) passing++;
			double seconds = (System.nanoTime() - begin) / 1e9;
			Multi.LOG.info("multi filter: fast math on one thread, {} structure seeds a second, {} in a million pass", (long) (rounds / seconds), passing * 1_000_000L / rounds);
		}
	}

	private synchronized void report(long count) {
		long now = System.nanoTime();
		if (now - this.lastReport < 30_000_000_000L) return;
		this.lastReport = now;
		double seconds = (now - this.started) / 1e9;
		Multi.LOG.info(
			"multi filter: {} structure seeds scanned ({}/s), {} passed the math; {} full seeds checked ({}/s), {} passed the structure check, {} passed the world check, {} rejected there{}",
			this.structureSeeds.get(), (long) (this.structureSeeds.get() / Math.max(1.0, seconds)), this.structurePassed.get(),
			count, (int) (count / Math.max(1.0, seconds)), this.passed.get(), this.verified.get(), this.rejected.get(),
			", phases: " + this.worldgen.phases() + ", portal loot: no slot " + this.worldgen.lootStats.get(0) + " chest count " + this.worldgen.lootStats.get(1) + " no table " + this.worldgen.lootStats.get(2) + " rolled " + this.worldgen.lootStats.get(3) + (AUDIT ? ", audit: math missed " + this.auditMissed.get() + ", math caught " + this.auditCaught.get() + " of " + (count - this.passed.get()) + " failing seeds" : "")
		);
	}

	public void stop() {
		this.stopped = true;
		this.wakeAll();
		for (Thread thread : this.threads) {
			try {
				thread.join(5000L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		Worldgen gen = this.worldgen;
		this.worldgen = null;
		if (gen != null) gen.close();
	}
}
