package multi;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class Native {
	private static final Linker LINKER = Linker.nativeLinker();
	private static SymbolLookup lib;
	private static MethodHandle init, camera, attach, gui, panorama, look, resize, show, hide, slotBegin, slotMesh, atlas, snapshot, fov, clouds, slotEnv, debug, windowShot, slotState, slotClear, pointer, press, select, volume, sound, recordFrame;
	private static long recordDone;
	private static boolean ready;

	private Native() {
	}

	public static boolean ready() {
		return ready;
	}

	public static synchronized boolean load(long nsWindow) {
		if (ready) return true;
		try {
			lib = SymbolLookup.libraryLookup(extract(), Arena.global());
			ValueLayout.OfInt i = ValueLayout.JAVA_INT;
			ValueLayout.OfFloat f = ValueLayout.JAVA_FLOAT;
			init = handle("mw_init", FunctionDescriptor.of(i, ValueLayout.JAVA_LONG));
			attach = handle("mw_attach", FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG));
			resize = handle("mw_resize", FunctionDescriptor.ofVoid(i, i, f));
			show = handle("mw_show", FunctionDescriptor.ofVoid(i));
			hide = handle("mw_hide", FunctionDescriptor.ofVoid(i));
			slotBegin = handle("mw_slot_begin", FunctionDescriptor.ofVoid(i, f, f, f, f, f, f));
			slotMesh = LINKER.downcallHandle(lib.find("mw_slot_mesh").orElseThrow(), FunctionDescriptor.ofVoid(i, ValueLayout.ADDRESS, i, i, f, f), Linker.Option.critical(true));
			atlas = LINKER.downcallHandle(lib.find("mw_atlas").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, i, i, i, i), Linker.Option.critical(true));
			snapshot = LINKER.downcallHandle(lib.find("mw_snapshot").orElseThrow(), FunctionDescriptor.of(i, ValueLayout.ADDRESS, i, i, f, i, f));
			slotState = handle("mw_slot_state", FunctionDescriptor.ofVoid(i, i, f, i));
			slotClear = handle("mw_slot_clear", FunctionDescriptor.ofVoid(i, f));
			pointer = handle("mw_pointer", FunctionDescriptor.of(i, f, f));
			press = handle("mw_press", FunctionDescriptor.ofVoid(i));
			select = handle("mw_select", FunctionDescriptor.ofVoid(i));
			camera = handle("mw_camera", FunctionDescriptor.ofVoid(i, f, f, f, f, f, f));
			volume = handle("mw_volume", FunctionDescriptor.ofVoid(f));
			fov = handle("mw_fov", FunctionDescriptor.ofVoid(f));
			debug = handle("mw_debug", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, i));
			windowShot = handle("mw_window_shot", FunctionDescriptor.of(i, ValueLayout.ADDRESS));
			clouds = LINKER.downcallHandle(lib.find("mw_clouds").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, i, i), Linker.Option.critical(true));
			gui = LINKER.downcallHandle(lib.find("mw_gui").orElseThrow(), FunctionDescriptor.ofVoid(i, ValueLayout.ADDRESS, i, i, ValueLayout.ADDRESS), Linker.Option.critical(true));
			panorama = handle("mw_panorama", FunctionDescriptor.ofVoid(i, ValueLayout.ADDRESS, i, f));
			look = handle("mw_look", FunctionDescriptor.ofVoid(f, f));
			slotEnv = LINKER.downcallHandle(lib.find("mw_slot_env").orElseThrow(), FunctionDescriptor.ofVoid(i, ValueLayout.ADDRESS), Linker.Option.critical(true));
			sound = handle("mw_sound", FunctionDescriptor.ofVoid(i, f, f));
			recordFrame = handle("mw_record_frame", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
			recordDone = lib.find("mw_record_done").orElseThrow().address();
			ready = (int) init.invokeExact(nsWindow) == 1;
		} catch (Throwable t) {
			Multi.LOG.error("multi: native wall failed to load", t);
			ready = false;
		}
		return ready;
	}

	private static MethodHandle handle(String name, FunctionDescriptor descriptor) {
		return LINKER.downcallHandle(lib.find(name).orElseThrow(), descriptor);
	}

	private static Path extract() throws Exception {
		try (InputStream in = Native.class.getResourceAsStream("/natives/libmultiwall.dylib")) {
			if (in == null) throw new IllegalStateException("libmultiwall.dylib is missing from the jar");
			Path dir = Files.createTempDirectory("multiwall");
			Path file = dir.resolve("libmultiwall.dylib");
			Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
			file.toFile().deleteOnExit();
			dir.toFile().deleteOnExit();
			return file;
		}
	}

	public static long recordFrame(long slotOut, long alphaOut) {
		if (!ready) return 0;
		try {
			return (long) recordFrame.invokeExact(slotOut, alphaOut);
		} catch (Throwable t) {
			return 0;
		}
	}

	public static long recordDone() {
		return ready ? recordDone : 0;
	}

	public static void resize(int width, int height, float scale) {
		if (!ready) return;
		try {
			resize.invokeExact(width, height, scale);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void attach(long nsWindow) {
		if (!ready || nsWindow == 0L) return;
		try {
			attach.invokeExact(nsWindow);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void show(int count) {
		if (!ready) return;
		try {
			show.invokeExact(count);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void hide(boolean animated) {
		if (!ready) return;
		try {
			hide.invokeExact(animated ? 1 : 0);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void slotBegin(int slot, float x, float y, float z, float yaw, float pitch, float fogEnd) {
		if (!ready) return;
		try {
			slotBegin.invokeExact(slot, x, y, z, yaw, pitch, fogEnd);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void slotMesh(int slot, int[] data, int opaque, int trans, float ox, float oz) {
		if (!ready) return;
		try {
			slotMesh.invokeExact(slot, MemorySegment.ofArray(data), opaque, trans, ox, oz);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void atlas(int[] pixels, int width, int height, int level, int levels) {
		if (!ready) return;
		try {
			atlas.invokeExact(MemorySegment.ofArray(pixels), width, height, level, levels);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void snapshot(String path, int width, int height, float scale, int frames) {
		if (!ready) return;
		try (Arena arena = Arena.ofConfined()) {
			int ignored = (int) snapshot.invokeExact(arena.allocateFrom(path), width, height, scale, frames, 0.016f);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void slotState(int slot, int state, float progress, int order) {
		if (!ready) return;
		try {
			slotState.invokeExact(slot, state, progress, order);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void slotClear(int slot, float delay) {
		if (!ready) return;
		try {
			slotClear.invokeExact(slot, delay);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int pointer(float x, float y) {
		if (!ready) return -1;
		try {
			return (int) pointer.invokeExact(x, y);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void press(int slot) {
		if (!ready) return;
		try {
			press.invokeExact(slot);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void select(int slot) {
		if (!ready) return;
		try {
			select.invokeExact(slot);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void camera(int slot, float x, float y, float z, float yaw, float pitch, float fov) {
		if (!ready) return;
		try {
			camera.invokeExact(slot, x, y, z, yaw, pitch, fov);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void clouds(int[] pixels, int width, int height) {
		if (!ready) return;
		try {
			clouds.invokeExact(MemorySegment.ofArray(pixels), width, height);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void gui(int kind, int[] pixels, int width, int height, int[] shape) {
		if (!ready) return;
		try {
			gui.invokeExact(kind, MemorySegment.ofArray(pixels), width, height, MemorySegment.ofArray(shape));
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void panorama(int face, int[] pixels, int size, float blur) {
		if (!ready) return;
		try (Arena arena = Arena.ofConfined()) {
			panorama.invokeExact(face, arena.allocateFrom(ValueLayout.JAVA_INT, pixels), size, blur);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void look(float guiScale, float spin) {
		if (!ready) return;
		try {
			look.invokeExact(guiScale, spin);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void slotEnv(int slot, float[] env) {
		if (!ready) return;
		try {
			slotEnv.invokeExact(slot, MemorySegment.ofArray(env));
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int windowShot(String path) {
		if (!ready) return 0;
		try (Arena arena = Arena.ofConfined()) {
			return (int) windowShot.invokeExact(arena.allocateFrom(path));
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static String debug() {
		if (!ready) return "not loaded";
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment out = arena.allocate(512);
			debug.invokeExact(out, 512);
			return out.getString(0);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void fov(float value) {
		if (!ready) return;
		try {
			fov.invokeExact(value);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void volume(float value) {
		if (!ready) return;
		try {
			volume.invokeExact(value);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void sound(int kind, float semitones, float delay) {
		if (!ready) return;
		try {
			sound.invokeExact(kind, semitones, delay);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}
}
