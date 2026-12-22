package seedfinder;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;

public final class Main {
	private Main() {
	}

	public static void main(String[] args) throws Exception {
		System.setProperty("log4j2.configurationFile", "seedfinder-log4j2.xml");
		Options options;
		FilterConfig config;
		try {
			options = Options.parse(args);
			if (options.help()) {
				System.out.println(Options.USAGE);
				return;
			}
			boolean fresh = !Files.exists(options.config());
			config = FilterConfig.load(options.config());
			if (fresh) System.out.println("made a settings file with the defaults at " + options.config().toAbsolutePath());
		} catch (IllegalArgumentException e) {
			System.err.println(e.getMessage());
			System.err.println();
			System.err.println(Options.USAGE);
			System.exit(2);
			return;
		}
		Path workspace = Files.createTempDirectory("seedfinder");
		Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(workspace)));
		System.out.println("loading world generation data");
		PrintStream out = System.out;
		PrintStream err = System.err;
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		System.setOut(out);
		System.setErr(err);
		int status = 0;
		try (Worldgen gen = Worldgen.load(Runnable::run, workspace, DataFixers.getDataFixer()).join()) {
			if (options.selfTest() > 0) status = selfTest(gen, config, options.selfTest()) ? 0 : 1;
			else if (!options.seeds().isEmpty()) check(gen, config, options.seeds());
			else search(gen, config, options);
		} catch (Exception e) {
			e.printStackTrace();
			status = 1;
		}
		System.exit(status);
	}

	private static void search(Worldgen gen, FilterConfig config, Options options) throws IOException, InterruptedException {
		String unchecked = config.spawns.stream().filter(type -> type != SpawnType.RUINED_PORTAL && !config.items.get(type).isEmpty()).map(SpawnType::id).collect(Collectors.joining(", "));
		if (!unchecked.isEmpty()) System.out.println("note: chest items are only checked for ruined portals, item rules are ignored for " + unchecked);
		try (SeedFile file = new SeedFile(options.out())) {
			System.out.println(
				"searching with " + options.threads() + (options.threads() == 1 ? " thread" : " threads") + " for up to " + options.minutes() + (options.minutes() == 1 ? " minute" : " minutes") + ", writing to " + options.out().toAbsolutePath()
					+ (file.loaded() == 0 ? "" : " (" + file.loaded() + " seeds in there already)")
			);
			new Search(gen, config, options, file).run();
		}
	}

	private static void check(Worldgen gen, FilterConfig config, List<Long> seeds) {
		for (long seed : seeds) {
			Candidate candidate = gen.check(seed, config);
			if (candidate == null) {
				System.out.println(seed + "\tdoes not pass");
				continue;
			}
			System.out.println(SeedFile.line(candidate));
			for (Candidate.Target target : candidate.targets()) {
				System.out.println("  " + target.structure().identifier().getPath() + " around " + target.box().getCenter().getX() + " " + target.box().getCenter().getZ());
			}
		}
	}

	private static boolean selfTest(Worldgen gen, FilterConfig config, int count) {
		StructureMath math = new StructureMath();
		SplittableRandom random = new SplittableRandom();
		int[] total = new int[5];
		var sets = Arrays.stream(SpawnType.values()).map(type -> type.set).distinct().toList();
		for (int i = 0; i < count; i++) {
			int[] tally = gen.selfTest(random.nextLong(), math, sets);
			for (int k = 0; k < total.length; k++) total[k] += tally[k];
		}
		System.out.println("structure positions: " + total[0] + " compared, " + total[1] + " wrong");
		System.out.println("nether structures: " + total[2] + " compared, " + total[4] + " wrong, " + total[3] + " bastions swapped for fortresses by the biome");
		int wrongSpawns = new FastCheck(gen, config, 0).spawnTest(count);
		System.out.println("spawn points: " + count + " compared, " + wrongSpawns + " wrong");
		return total[1] + total[4] + wrongSpawns == 0;
	}

	private static void delete(Path directory) {
		try (Stream<Path> files = Files.walk(directory)) {
			for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
		} catch (IOException ignored) {
		}
	}
}
