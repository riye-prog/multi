package seedfinder;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class Search {
	private static final int UPPER_TRIES = 64;
	private static final int KEPT_PER_STRUCTURE_SEED = 4;
	private static final long MOST_ERRORS = 100L;
	private static final long REPORT_EVERY = 10_000_000_000L;

	private final Worldgen gen;
	private final Options options;
	private final SeedFile file;
	private final FilterConfig portalConfig;
	private final FilterConfig fullConfig;
	private final FastFilter portalFilter;
	private final FastFilter fullFilter;
	private final FastCheck portalCheck;
	private final AtomicLong scanned = new AtomicLong();
	private final AtomicLong checked = new AtomicLong();
	private final AtomicLong found = new AtomicLong();
	private final AtomicLong audited = new AtomicLong();
	private final AtomicLong auditFailed = new AtomicLong();
	private final AtomicReference<Candidate> best = new AtomicReference<>();
	private final AtomicReference<Throwable> failure = new AtomicReference<>();
	private final AtomicLong errors = new AtomicLong();
	private volatile boolean done;

	public Search(Worldgen gen, FilterConfig config, Options options, SeedFile file) {
		this.gen = gen;
		this.options = options;
		this.file = file;
		List<SpawnType> others = config.spawns.stream().filter(type -> type != SpawnType.RUINED_PORTAL).toList();
		this.portalConfig = config.spawns.contains(SpawnType.RUINED_PORTAL) ? config.withSpawns(List.of(SpawnType.RUINED_PORTAL)) : null;
		this.fullConfig = this.portalConfig == null || !others.isEmpty() ? config.withSpawns(others) : null;
		int portalRange = Math.max(-Worldgen.ASSUMED_SPAWN_RANGE, 32 - config.spawnDistance);
		this.portalFilter = this.portalConfig == null ? null : gen.fastFilter(this.portalConfig, portalRange);
		this.portalCheck = this.portalConfig == null ? null : new FastCheck(gen, this.portalConfig, portalRange);
		this.fullFilter = this.fullConfig == null ? null : gen.fastFilter(this.fullConfig, Worldgen.ASSUMED_SPAWN_RANGE);
	}

	public void run() throws InterruptedException {
		long started = System.nanoTime();
		long deadline = started + this.options.minutes() * 60_000_000_000L;
		List<Thread> workers = new ArrayList<>();
		for (int i = 0; i < this.options.threads(); i++) {
			boolean portalsFirst = i % 2 == 0;
			Thread thread = new Thread(() -> this.work(portalsFirst), "search-" + i);
			thread.setDaemon(true);
			workers.add(thread);
			thread.start();
		}
		long nextReport = started + REPORT_EVERY;
		while (!this.done) {
			Thread.sleep(100L);
			long now = System.nanoTime();
			if (now >= deadline) this.done = true;
			if (now >= nextReport && !this.done) {
				this.report(started);
				nextReport = now + REPORT_EVERY;
			}
		}
		for (Thread thread : workers) thread.join();
		if (this.failure.get() != null) throw new IllegalStateException("the search stopped early", this.failure.get());
		this.report(started);
	}

	private void work(boolean portals) {
		StructureMath math = new StructureMath();
		SplittableRandom random = new SplittableRandom();
		boolean both = this.portalConfig != null && this.fullConfig != null;
		boolean portalTurn = this.portalConfig != null && (portals || !both);
		while (!this.done) {
			try {
				if (portalTurn) this.searchPortals(random, math);
				else this.searchFull(random, math);
			} catch (Throwable t) {
				this.failed(t);
			}
			if (both && this.options.threads() == 1) portalTurn = !portalTurn;
		}
	}

	private void failed(Throwable t) {
		long count = this.errors.incrementAndGet();
		if (count <= 3) t.printStackTrace();
		if (count < MOST_ERRORS && !(t instanceof Error) && !(t instanceof UncheckedIOException)) return;
		this.failure.compareAndSet(null, t);
		this.done = true;
	}

	private long structureSeed(FastFilter filter, SplittableRandom random, StructureMath math) {
		long seed;
		long tries = 0;
		do {
			seed = random.nextLong() & StructureMath.MASK48;
			tries++;
		} while (!filter.test(seed, math) && !this.done);
		this.scanned.addAndGet(tries);
		return seed;
	}

	private static long withUpperBits(long structureSeed, SplittableRandom random) {
		return ((long) random.nextInt(1 << 16) << 48) | structureSeed;
	}

	private void searchPortals(SplittableRandom random, StructureMath math) {
		long structureSeed = this.structureSeed(this.portalFilter, random, math);
		if (this.done) return;
		FastCheck.Plan plan = this.portalCheck.plan(structureSeed, math);
		if (plan == null) return;
		int kept = 0;
		for (int i = 0; i < UPPER_TRIES && kept < KEPT_PER_STRUCTURE_SEED && !this.done; i++) {
			Candidate candidate = this.portalCheck.check(plan, withUpperBits(structureSeed, random));
			this.checked.incrementAndGet();
			if (candidate == null || !this.keep(candidate)) continue;
			kept++;
			if (this.options.audit() > 0 && this.found.get() % this.options.audit() == 0) this.audit(candidate);
		}
	}

	private void searchFull(SplittableRandom random, StructureMath math) {
		long structureSeed = this.structureSeed(this.fullFilter, random, math);
		for (int i = 0; i < UPPER_TRIES && !this.done; i++) {
			Candidate candidate = this.gen.check(withUpperBits(structureSeed, random), this.fullConfig);
			this.checked.incrementAndGet();
			if (candidate != null && this.keep(candidate)) return;
		}
	}

	private synchronized boolean keep(Candidate candidate) {
		if (this.done || !this.file.add(candidate)) return false;
		this.best.accumulateAndGet(candidate, (now, next) -> now == null || next.score() < now.score() ? next : now);
		if (this.found.incrementAndGet() >= this.options.count()) this.done = true;
		return true;
	}

	private void audit(Candidate candidate) {
		Candidate slow = this.gen.check(candidate.seed(), this.portalConfig);
		this.audited.incrementAndGet();
		if (slow != null && Math.abs(slow.score() - candidate.score()) <= 0.01) return;
		this.auditFailed.incrementAndGet();
		System.out.println("audit: seed " + candidate.seed() + " scored " + candidate.score() + " the fast way and " + (slow == null ? "failed" : slow.score()) + " the slow way");
	}

	private void report(long started) {
		double seconds = Math.max(1e-9, (System.nanoTime() - started) / 1e9);
		Candidate top = this.best.get();
		System.out.printf(
			"%.0f s: found %,d (%.1f a second), checked %,d, scanned %,d structure seeds%s%n",
			seconds, this.found.get(), this.found.get() / seconds, this.checked.get(), this.scanned.get(),
			top == null ? "" : ", best so far " + top.seed() + " with a score of " + (int) top.score()
		);
		if (this.options.audit() > 0) System.out.println("audit: " + this.audited.get() + " checked again the slow way, " + this.auditFailed.get() + " did not match");
		if (this.options.stats()) {
			System.out.println("time: " + this.gen.phases());
			System.out.println("dropped: " + this.gen.funnel());
		}
	}
}
