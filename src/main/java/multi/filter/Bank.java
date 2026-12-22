package multi.filter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;

public final class Bank {
	private final Worldgen gen;
	private final FilterConfig config;
	private final FastFilter fast;
	private final FastCheck check;
	private final AtomicLong plans = new AtomicLong();
	private final AtomicLong planNanos = new AtomicLong();
	private final AtomicLong scanNanos = new AtomicLong();
	private final AtomicLong audited = new AtomicLong();
	private final AtomicLong auditFailed = new AtomicLong();
	private final AtomicLong auditScoreDiffers = new AtomicLong();
	private static final int AUDIT_EVERY = Integer.getInteger("multi.bank.audit", 0);
	private final BufferedWriter out;
	private final long target;
	private final long deadline;
	private final int uppers;
	private final int perStructure;
	private final Set<Long> seen = ConcurrentHashMap.newKeySet();
	private final AtomicLong structureSeeds = new AtomicLong();
	private final AtomicLong structurePassed = new AtomicLong();
	private final AtomicLong checked = new AtomicLong();
	private final AtomicLong banked = new AtomicLong();
	private volatile boolean done;

	private Bank(Worldgen gen, FilterConfig config, BufferedWriter out, long target, long deadline, int uppers, int perStructure, int spawnRange) {
		this.gen = gen;
		this.config = config;
		this.fast = gen.fastFilter(config, spawnRange);
		this.check = new FastCheck(gen, config, spawnRange);
		this.out = out;
		this.target = target;
		this.deadline = deadline;
		this.uppers = uppers;
		this.perStructure = perStructure;
	}

	public static void main(String[] args) throws Exception {
		Path configPath = Path.of(System.getProperty("multi.bank.config", "config/multi-filter.properties"));
		Path outPath = Path.of(System.getProperty("multi.bank.out", "config/multi-seeds.txt"));
		long target = Long.getLong("multi.bank.count", 100_000L);
		long minutes = Long.getLong("multi.bank.minutes", 30L);
		int threads = Integer.getInteger("multi.bank.threads", Runtime.getRuntime().availableProcessors());
		int uppers = Integer.getInteger("multi.bank.uppers", 64);
		int perStructure = Integer.getInteger("multi.bank.perstructure", 4);
		int spawnRange = Integer.getInteger("multi.filter.spawnrange", -64);
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		FilterConfig config = FilterConfig.load(configPath);
		System.out.println("bank: loading world generation data");
		Worldgen gen = Worldgen.load(Runnable::run, Path.of("."), DataFixers.getDataFixer()).join();
		Files.createDirectories(outPath.toAbsolutePath().getParent());
		try (BufferedWriter out = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
			Bank bank = new Bank(gen, config, out, target, System.nanoTime() + minutes * 60_000_000_000L, uppers, perStructure, spawnRange);
			System.out.println("bank: " + threads + " threads, up to " + target + " seeds or " + minutes + " minutes, writing " + outPath.toAbsolutePath());
			int spawnTest = Integer.getInteger("multi.bank.spawntest", 0);
			long debug = Long.getLong("multi.bank.debug", 0L);
			if (debug != 0L) {
				bank.check.debug(debug, new StructureMath());
				Candidate slow = gen.check(debug, config);
				System.out.println("bank: debug: slow " + (slow == null ? "null" : slow.targets().getFirst().nether().summary()));
			} else if (spawnTest > 0) System.out.println("bank: spawn test: " + bank.check.spawnTest(spawnTest));
			else bank.run(threads);
		}
		gen.close();
		System.exit(0);
	}

	private void run(int threads) throws InterruptedException {
		long started = System.nanoTime();
		List<Thread> workers = new ArrayList<>();
		for (int i = 0; i < threads; i++) {
			Thread thread = new Thread(this::work, "bank-" + i);
			thread.setDaemon(true);
			workers.add(thread);
			thread.start();
		}
		while (!this.done) {
			Thread.sleep(10_000L);
			if (System.nanoTime() > this.deadline || this.banked.get() >= this.target) this.done = true;
			this.report(started);
		}
		for (Thread thread : workers) thread.join(30_000L);
		this.report(started);
	}

	private void report(long started) {
		double seconds = Math.max(1e-9, (System.nanoTime() - started) / 1e9);
		System.out.printf(
			"bank: %.0f s, %d banked (%.1f/s), %d full seeds checked (%.0f/s), %d structure seeds scanned, %d passed the math, %d had a nether plan%n",
			seconds, this.banked.get(), this.banked.get() / seconds, this.checked.get(), this.checked.get() / seconds, this.structureSeeds.get(), this.structurePassed.get(), this.plans.get()
		);
		if (AUDIT_EVERY > 0) System.out.println("bank: audit: " + this.audited.get() + " rechecked the slow way, " + this.auditFailed.get() + " failed it, " + this.auditScoreDiffers.get() + " scored differently");
		System.out.println("bank: phases: " + this.gen.phases() + ", math scan total " + this.scanNanos.get() / 1_000_000_000L + " s, plans " + this.structurePassed.get() + "x " + String.format("%.2f", this.planNanos.get() / 1e6 / Math.max(1, this.structurePassed.get())) + " ms, total " + this.planNanos.get() / 1_000_000_000L + " s");
		System.out.println("bank: funnel: " + this.gen.funnel());
		synchronized (this.out) {
			try {
				this.out.flush();
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		}
	}

	private void work() {
		StructureMath math = new StructureMath();
		SplittableRandom random = new SplittableRandom();
		while (!this.done) {
			long structureSeed;
			long scanned = 0;
			long scanStart = System.nanoTime();
			do {
				structureSeed = random.nextLong() & StructureMath.MASK48;
				scanned++;
			} while (!this.fast.test(structureSeed, math) && !this.done);
			this.structureSeeds.addAndGet(scanned);
			long planStart = System.nanoTime();
			this.scanNanos.addAndGet(planStart - scanStart);
			this.structurePassed.incrementAndGet();
			FastCheck.Plan plan;
			try {
				plan = this.check.plan(structureSeed, math);
			} catch (Throwable t) {
				t.printStackTrace();
				continue;
			}
			this.planNanos.addAndGet(System.nanoTime() - planStart);
			if (plan == null) continue;
			this.plans.incrementAndGet();
			int kept = 0;
			for (int i = 0; i < this.uppers && kept < this.perStructure && !this.done; i++) {
				long seed = ((long) random.nextInt(1 << 16) << 48) | structureSeed;
				Candidate candidate;
				try {
					candidate = this.check.check(plan, seed);
				} catch (Throwable t) {
					t.printStackTrace();
					continue;
				}
				this.checked.incrementAndGet();
				if (candidate == null || !this.seen.add(seed)) continue;
				kept++;
				if (AUDIT_EVERY > 0 && this.banked.get() % AUDIT_EVERY == 0) this.audit(candidate);
				this.write(candidate);
			}
		}
	}

	private void audit(Candidate candidate) {
		Candidate slow = this.gen.check(candidate.seed(), this.config);
		this.audited.incrementAndGet();
		if (slow == null) {
			this.auditFailed.incrementAndGet();
			System.out.println("bank: audit: seed " + candidate.seed() + " passed fast but not slow, fast said " + candidate.targets().getFirst().nether().summary());
			return;
		}
		double slowPortal = slow.targets().stream().filter(t -> t.type() == SpawnType.RUINED_PORTAL).mapToDouble(Candidate.Target::score).min().orElse(Double.NaN);
		if (Math.abs(slowPortal - candidate.score()) > 0.01) {
			this.auditScoreDiffers.incrementAndGet();
			System.out.println("bank: audit: seed " + candidate.seed() + " fast score " + candidate.score() + " slow " + slowPortal + " fast " + candidate.targets().getFirst().nether().summary() + " slow " + slow.targets().getFirst().nether().summary());
		}
	}

	private void write(Candidate candidate) {
		Candidate.Target best = candidate.targets().stream().min(java.util.Comparator.comparingDouble(Candidate.Target::score)).orElse(null);
		String line = candidate.seed() + "\t" + (int) candidate.score() + "\t" + (best == null ? "-" : best.type().id() + "\t" + best.nether().summary());
		synchronized (this.out) {
			try {
				this.out.write(line);
				this.out.newLine();
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		}
		if (this.banked.incrementAndGet() >= this.target) this.done = true;
	}
}
