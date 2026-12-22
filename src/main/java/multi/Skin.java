package multi;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.client.resources.metadata.gui.GuiMetadataSection;
import net.minecraft.client.resources.metadata.gui.GuiSpriteScaling;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Util;

public final class Skin {
	private record Piece(String texture, int width, int height, int left, int top, int right, int bottom) {
		Piece(String texture, int width, int height) {
			this(texture, width, height, 0, 0, 0, 0);
		}
	}

	private static final Piece[] PIECES = {
		new Piece("gui/sprites/widget/slot_frame", 80, 80, 3, 3, 3, 3),
		new Piece("gui/sprites/hud/hotbar_selection", 24, 23, 4, 4, 4, 3),
		new Piece("gui/sprites/widget/locked_button", 20, 20),
		new Piece("gui/sprites/world_list/join", 32, 32),
		new Piece("gui/sprites/hud/experience_bar_background", 182, 5),
		new Piece("gui/sprites/hud/experience_bar_progress", 182, 5),
		new Piece("item/ender_eye", 16, 16),
		new Piece("block/dirt", 16, 16),
		new Piece("gui/menu_background", 16, 16),
		new Piece("gui/menu_list_background", 16, 16)
	};
	private static final int[] FACES = {1, 3, 5, 4, 0, 2};
	private static final Object LOCK = new Object();
	private static Object loadedFor;
	private static int loadedBlur = -1;

	private Skin() {
	}

	public static void sync(Minecraft mc, Object resources) {
		if (!Native.ready() || resources == null) return;
		int blur = mc.options.getMenuBackgroundBlurriness();
		boolean pieces = resources != loadedFor;
		if (!pieces && blur == loadedBlur) return;
		loadedFor = resources;
		loadedBlur = blur;
		ResourceManager manager = mc.getResourceManager();
		Util.backgroundExecutor().execute(() -> {
			synchronized (LOCK) {
				if (pieces) loadPieces(manager);
				loadPanorama(manager, blur);
			}
		});
	}

	public static int loadPieces(ResourceManager manager) {
		int loaded = 0;
		for (int i = 0; i < PIECES.length; i++) {
			Piece piece = PIECES[i];
			Resource resource = manager.getResource(Identifier.withDefaultNamespace("textures/" + piece.texture + ".png")).orElse(null);
			if (resource == null) continue;
			try (InputStream in = resource.open(); NativeImage image = NativeImage.read(in)) {
				int[] shape = {piece.width, piece.height, piece.left, piece.top, piece.right, piece.bottom};
				if (resource.metadata().getSection(GuiMetadataSection.TYPE).map(GuiMetadataSection::scaling).orElse(null) instanceof GuiSpriteScaling.NineSlice nine) {
					shape = new int[] {nine.width(), nine.height(), nine.border().left(), nine.border().top(), nine.border().right(), nine.border().bottom()};
				}
				int width = image.getWidth();
				FrameSize frame = resource.metadata().getSection(AnimationMetadataSection.TYPE).map(section -> section.calculateFrameSize(width, image.getHeight())).orElse(new FrameSize(width, image.getHeight()));
				int[] all = image.getPixels();
				int[] pixels = new int[frame.width() * frame.height()];
				for (int y = 0; y < frame.height(); y++) System.arraycopy(all, y * width, pixels, y * frame.width(), frame.width());
				Native.gui(i, pixels, frame.width(), frame.height(), shape);
				loaded++;
			} catch (IOException | RuntimeException e) {
				Multi.LOG.warn("multi: could not load {}", piece.texture, e);
			}
		}
		return loaded;
	}

	public static boolean loadPanorama(ResourceManager manager, int blur) {
		int size = 0;
		for (int face = 0; face < FACES.length; face++) {
			try (InputStream in = manager.open(Identifier.withDefaultNamespace("textures/gui/title/background/panorama_" + FACES[face] + ".png")); NativeImage image = NativeImage.read(in)) {
				if (image.getWidth() != image.getHeight() || (face > 0 && image.getWidth() != size)) return false;
				size = image.getWidth();
				Native.panorama(face, image.getPixels(), size, blur);
			} catch (IOException | RuntimeException e) {
				Multi.LOG.warn("multi: could not load the panorama", e);
				return false;
			}
		}
		return true;
	}
}
