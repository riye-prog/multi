package seedfinder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public record Options(Path config, Path out, long minutes, long count, int threads, int audit, int selfTest, List<Long> seeds, boolean stats, boolean help) {
	public static final String USAGE = String.join(System.lineSeparator(),
		"usage: seedfinder [options]",
		"",
		"  --minutes <n>     how long to search (default 10)",
		"  --count <n>       stop after this many seeds (default no limit)",
		"  --threads <n>     how many threads to use (default all of them)",
		"  --config <file>   settings file (default config.properties)",
		"  --out <file>      where seeds go, new ones are added to the end (default seeds.txt)",
		"  --check <seed>    check one seed against the settings instead of searching, can be repeated",
		"  --stats           print where the time goes and why seeds get dropped",
		"  --audit <n>       check every nth portal seed again the slow way",
		"  --selftest <n>    compare the shortcuts with the real game code on n random seeds",
		"  --help            show this"
	);

	public static Options parse(String[] args) {
		Path config = Path.of("config.properties");
		Path out = Path.of("seeds.txt");
		long minutes = 10;
		long count = Long.MAX_VALUE;
		int threads = Runtime.getRuntime().availableProcessors();
		int audit = 0;
		int selfTest = 0;
		List<Long> seeds = new ArrayList<>();
		boolean stats = false;
		boolean help = false;
		for (int i = 0; i < args.length; i++) {
			String name = args[i];
			switch (name) {
				case "--help", "-h" -> help = true;
				case "--stats" -> stats = true;
				case "--minutes", "--count", "--threads", "--config", "--out", "--check", "--audit", "--selftest" -> {
					if (++i >= args.length) throw new IllegalArgumentException(name + " needs a value");
					String value = args[i];
					switch (name) {
						case "--minutes" -> minutes = positive(name, value, 1_000_000L);
						case "--count" -> count = positive(name, value, Long.MAX_VALUE);
						case "--threads" -> threads = (int) positive(name, value, 1024L);
						case "--audit" -> audit = (int) positive(name, value, Integer.MAX_VALUE);
						case "--selftest" -> selfTest = (int) positive(name, value, Integer.MAX_VALUE);
						case "--check" -> seeds.add(number(name, value));
						case "--out" -> out = Path.of(value);
						default -> {
							config = Path.of(value);
							if (!Files.exists(config)) throw new IllegalArgumentException("there is no settings file at " + config);
						}
					}
				}
				default -> throw new IllegalArgumentException("unknown option " + name);
			}
		}
		return new Options(config, out, minutes, count, threads, audit, selfTest, List.copyOf(seeds), stats, help);
	}

	private static long number(String name, String value) {
		try {
			return Long.parseLong(value.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(name + " needs a whole number, not '" + value + "'");
		}
	}

	private static long positive(String name, String value, long most) {
		long parsed = number(name, value);
		if (parsed < 1 || parsed > most) throw new IllegalArgumentException(name + " has to be between 1 and " + most);
		return parsed;
	}
}
