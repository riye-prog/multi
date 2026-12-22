package multi;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;
import net.minecraft.world.Difficulty;

public final class Config {
	public int worlds = 4;
	public int radius = 24;
	public int parallel = 2;
	public float volume = 0.8f;
	public boolean generateWhilePlaying = false;
	public boolean deleteAbandoned = false;
	public Difficulty difficulty = Difficulty.EASY;
	public boolean hardcore = false;

	public static Config load(Path path) {
		Config c = new Config();
		Properties p = new Properties();
		if (Files.exists(path)) {
			try (InputStream in = Files.newInputStream(path)) {
				p.load(in);
			} catch (Exception e) {
				Multi.LOG.warn("multi: could not read {}", path, e);
			}
		}
		c.worlds = clamp(integer(p, "worlds", c.worlds), 1, 16);
		c.radius = clamp(integer(p, "prepare_distance", c.radius), 0, 32);
		c.parallel = clamp(integer(p, "parallel", c.parallel), 1, 8);
		c.volume = Math.max(0f, Math.min(1f, decimal(p, "volume", c.volume)));
		c.generateWhilePlaying = Boolean.parseBoolean(p.getProperty("generate_while_playing", "false").trim());
		c.deleteAbandoned = Boolean.parseBoolean(p.getProperty("delete_abandoned", "false").trim());
		String chosen = p.getProperty("difficulty", "easy").trim().toUpperCase(Locale.ROOT);
		c.hardcore = chosen.equals("HARDCORE");
		try {
			c.difficulty = c.hardcore ? Difficulty.HARD : Difficulty.valueOf(chosen);
		} catch (IllegalArgumentException e) {
			c.difficulty = Difficulty.EASY;
		}
		p.setProperty("worlds", Integer.toString(c.worlds));
		p.setProperty("prepare_distance", Integer.toString(c.radius));
		p.setProperty("parallel", Integer.toString(c.parallel));
		p.setProperty("volume", Float.toString(c.volume));
		p.setProperty("generate_while_playing", Boolean.toString(c.generateWhilePlaying));
		p.setProperty("delete_abandoned", Boolean.toString(c.deleteAbandoned));
		p.setProperty("difficulty", c.hardcore ? "hardcore" : c.difficulty.name().toLowerCase(Locale.ROOT));
		try {
			Files.createDirectories(path.getParent());
			try (OutputStream out = Files.newOutputStream(path)) {
				p.store(out, "multi");
			}
		} catch (Exception e) {
			Multi.LOG.warn("multi: could not write {}", path, e);
		}
		return c;
	}

	private static int integer(Properties p, String key, int fallback) {
		try {
			return Integer.parseInt(p.getProperty(key, Integer.toString(fallback)).trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static float decimal(Properties p, String key, float fallback) {
		try {
			return Float.parseFloat(p.getProperty(key, Float.toString(fallback)).trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}
}
