package seedfinder;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

public final class SeedFile implements AutoCloseable {
	private final Set<Long> known = new HashSet<>();
	private final BufferedWriter writer;
	private final int loaded;

	public SeedFile(Path path) throws IOException {
		Files.createDirectories(path.toAbsolutePath().getParent());
		boolean unfinishedLine = false;
		if (Files.exists(path)) {
			String text = Files.readString(path);
			unfinishedLine = !text.isEmpty() && !text.endsWith("\n");
			text.lines().forEach(line -> {
				try {
					this.known.add(Long.parseLong(line.split("\t", 2)[0].trim()));
				} catch (NumberFormatException ignored) {
				}
			});
		}
		this.loaded = this.known.size();
		this.writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		if (unfinishedLine) this.writer.newLine();
	}

	public int loaded() {
		return this.loaded;
	}

	public synchronized boolean add(Candidate candidate) {
		if (!this.known.add(candidate.seed())) return false;
		try {
			this.writer.write(line(candidate));
			this.writer.newLine();
			this.writer.flush();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return true;
	}

	public static String line(Candidate candidate) {
		String start = candidate.seed() + "\t" + (int) candidate.score() + "\t";
		return candidate.targets().stream().min(Comparator.comparingDouble(Candidate.Target::score))
			.map(best -> start + best.type().id() + "\t" + best.nether().summary())
			.orElseGet(() -> start + "-\t" + candidate.nether().summary());
	}

	@Override
	public synchronized void close() throws IOException {
		this.writer.close();
	}
}
