package multi;

import multi.filter.FilterConfig;
import multi.filter.SeedFinder;
import com.mojang.blaze3d.platform.Window;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.resources.Identifier;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Multi implements ClientModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("multi");
	public static Config config;
	public static WorldQueue queue;
	public static KeyMapping wallKey;
	public static KeyMapping resetKey;
	private static boolean nativeTried;

	@Override
	public void onInitializeClient() {
		config = Config.load(FabricLoader.getInstance().getConfigDir().resolve("multi.properties"));
		queue = new WorldQueue(config, FabricLoader.getInstance().getConfigDir().resolve("multi-pending.txt"));
		FilterConfig filter = FilterConfig.load(FabricLoader.getInstance().getConfigDir().resolve("multi-filter.properties"));
		if (filter.enabled) queue.finder = new SeedFinder(filter, config.worlds * 2, () -> queue.allowBackground, FabricLoader.getInstance().getConfigDir());
	}

	public static KeyMapping[] createKeys() {
		if (wallKey == null) {
			KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("multi", "multi"));
			wallKey = new KeyMapping("key.multi.wall", 63, category);
			resetKey = new KeyMapping("key.multi.reset", 64, category);
		}
		return new KeyMapping[] {wallKey, resetKey};
	}

	public static String translate(String key) {
		return switch (key) {
			case "key.multi.wall" -> "World Wall";
			case "key.multi.reset" -> "Reset";
			case "key.category.multi.multi" -> "Multi";
			default -> null;
		};
	}

	public static long nsWindow(Window window) {
		return SDLProperties.SDL_GetPointerProperty(SDLVideo.SDL_GetWindowProperties(window.handle()), SDLVideo.SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, 0L);
	}

	public static void tick(Minecraft mc) {
		if (queue == null) return;
		if (!nativeTried && mc.getWindow() != null && mc.gui.overlay() == null) {
			nativeTried = true;
			if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
				Window window = mc.getWindow();
				long nsWindow = nsWindow(window);
				if (nsWindow != 0L && Native.load(nsWindow)) Native.volume(config.volume);
			}
			queue.cleanLeftovers(mc);
		}
		if (!nativeTried) return;
		queue.tick(mc);
		if (AUTOTEST) autotest(mc);
	}

	static final boolean AUTOTEST = Boolean.getBoolean("multi.autotest");
	private static int testStep;
	private static int testFs;
	private static Object testLevel;
	private static long testJoin;
	private static int testMark;
	private static boolean testGrabbed;
	private static int testTicks;

	private static void autotest(Minecraft mc) {
		testTicks++;
		if (mc.level != testLevel) {
			testLevel = mc.level;
			testJoin = System.nanoTime();
			testMark = 0;
		}
		if (mc.level != null && testMark < 3) {
			int r = mc.options.getEffectiveRenderDistance();
			int full = (r * 2 + 1) * (r * 2 + 1);
			int loaded = mc.level.getChunkSource().getLoadedChunksCount();
			long ms = (System.nanoTime() - testJoin) / 1000000L;
			if (testMark == 0 && loaded >= full / 4) {
				testMark = 1;
				LOG.info("multi autotest chunks: quarter ({}) at {} ms", loaded, ms);
			}
			if (testMark == 1 && loaded >= full) {
				testMark = 2;
				LOG.info("multi autotest chunks: all {} received at {} ms", loaded, ms);
			}
			if (testMark == 2 && mc.levelRenderer.hasRenderedAllSections()) {
				testMark = 3;
				LOG.info("multi autotest chunks: all sections built at {} ms", ms);
			}
		}
		Screen screen = mc.gui.screen();
		if (screen instanceof net.minecraft.client.gui.screens.PauseScreen) {
			mc.gui.setScreen(null);
			return;
		}
		if (testStep == 0 && mc.level == null && System.getProperty("multi.autotest.fs") != null && testFs < 3) {
			if (testFs == 0 && testTicks > 40) {
				mc.getWindow().setExclusiveFullscreen(!"borderless".equals(System.getProperty("multi.autotest.fs")));
				mc.getWindow().setFullscreen(true);
				testFs = 1;
			} else if (testFs == 1 && testTicks > 140) {
				LOG.info("multi autotest fs: in fullscreen={} {}", mc.getWindow().isExclusiveFullscreen(), Native.debug());
				if (!"stay".equals(System.getProperty("multi.autotest.fs"))) mc.getWindow().setFullscreen(false);
				testFs = 2;
			} else if (testFs == 2 && testTicks > 240) {
				LOG.info("multi autotest fs: back, fullscreen={} {}", mc.getWindow().isExclusiveFullscreen(), Native.debug());
				testFs = 3;
			}
		} else if (testStep == 0 && mc.level == null && testTicks > 40) {
			mc.gui.setScreen(new WallScreen());
			step("wall opened");
		} else if ((testStep == 1 || testStep == 4) && screen instanceof WallScreen && testTicks > 60) {
			int ready = 0;
			for (int i = 0; i < queue.size(); i++) {
				QueuedWorld w = queue.get(i);
				if (w != null && w.state == QueuedWorld.READY && (w.finished() || System.getProperty("multi.autotest.early") != null)) ready++;
			}
			if (ready == queue.size() || testTicks > 2400) {
				if (testStep == 1) {
					queue.toggleLock(queue.get(1));
					String shot = System.getProperty("multi.autotest.shot");
					if (shot != null) Native.snapshot(shot, mc.getWindow().getWidth(), mc.getWindow().getHeight(), 2f, 2);
					step("all ready=" + ready + ", locked slot 1, window shot " + (shot == null ? 0 : Native.windowShot(shot + ".w1.png")));
				} else {
					String state = Native.debug() + " window shot " + Native.windowShot(System.getProperty("multi.autotest.shot", "/dev/null") + ".w2.png");
					queue.play(mc, queue.get(0));
					step("playing slot 0 from wall, ready=" + ready + " native " + state);
				}
			}
		} else if (testStep == 2 && testTicks > 100) {
			queue.play(mc, queue.get(0));
			String shot = System.getProperty("multi.autotest.shot");
			if (shot != null) Native.snapshot(shot + ".zoom.png", mc.getWindow().getWidth(), mc.getWindow().getHeight(), 2f, 150);
			step("playing slot 0");
		} else if (testStep == 3 && !testGrabbed && mc.level != null && mc.player != null && screen == null && testTicks > 120) {
			testGrabbed = true;
			String shot = System.getProperty("multi.autotest.shot");
			if (shot != null) {
				net.minecraft.client.Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
					try {
						image.writeToFile(java.nio.file.Path.of(shot + ".game.png"));
					} catch (java.io.IOException e) {
						LOG.warn("multi autotest grab failed", e);
					} finally {
						image.close();
					}
				});
			}
		} else if (testStep == 3 && mc.level != null && mc.player != null && screen == null && testTicks > 200) {
			String where = "in world at " + mc.player.blockPosition() + " fps=" + mc.getFps() + ", reset to queued world";
			queue.reset(mc);
			step(where);
		} else if (testStep == 4 && mc.level != null && mc.player != null && screen == null && testTicks > 160) {
			String where = "in queued world at " + mc.player.blockPosition() + " fps=" + mc.getFps() + ", left to wall";
			mc.keyboardHandler.keyPress(mc.getWindow().handle(), 1, new KeyEvent(63, 63, 0, false));
			mc.keyboardHandler.keyPress(mc.getWindow().handle(), 1, new KeyEvent(63, 63, 0, false));
			mc.keyboardHandler.keyPress(mc.getWindow().handle(), 0, new KeyEvent(63, 63, 0, false));
			testStep = 3;
			step(where);
		} else if (testStep == 5 && mc.level != null && mc.player != null && screen == null && testTicks > 160) {
			step("in third world at " + mc.player.blockPosition() + " fps=" + mc.getFps() + ", quitting the vanilla way; native " + Native.debug());
			mc.disconnectFromWorld(net.minecraft.client.multiplayer.ClientLevel.DEFAULT_QUIT_MESSAGE);
		} else if (testStep == 6 && screen instanceof TitleScreen && testTicks > 60) {
			mc.keyboardHandler.keyPress(mc.getWindow().handle(), 1, new KeyEvent(64, 64, 0, false));
			boolean handled = mc.gui.screen() instanceof WallScreen;
			step("pressed wall key on title, handled=" + handled + " screen=" + mc.gui.screen());
		} else if (testStep == 7 && testTicks > 40) {
			step("after key: screen=" + mc.gui.screen() + " native " + Native.debug() + " window shot " + Native.windowShot(System.getProperty("multi.autotest.shot", "/dev/null") + ".w3.png"));
		} else if (testStep == 8 && testTicks > 40) {
			step("later: native " + Native.debug());
			mc.stop();
		}
	}

	private static void step(String message) {
		LOG.info("multi autotest step {}: {}", testStep, message);
		testStep++;
		testTicks = 0;
	}

	public static boolean onKey(Minecraft mc, KeyEvent event) {
		if (queue == null || wallKey == null || mc.gui.overlay() != null) return false;
		boolean wall = wallKey.matches(event), reset = resetKey.matches(event);
		if (!wall && !reset) return false;
		Screen screen = mc.gui.screen();
		if (screen instanceof WallScreen) return false;
		if (event.repeat() || !queue.finishJoining()) return true;
		boolean inWorld = mc.level != null && mc.getSingleplayerServer() != null;
		if (inWorld && (screen == null || screen instanceof net.minecraft.client.gui.screens.PauseScreen || screen instanceof net.minecraft.client.gui.screens.DeathScreen)) {
			if (wall) queue.leaveToWall(mc);
			else queue.reset(mc);
			return true;
		}
		if (mc.level == null && screen instanceof TitleScreen) {
			mc.gui.setScreen(new WallScreen());
			return true;
		}
		return false;
	}
}
