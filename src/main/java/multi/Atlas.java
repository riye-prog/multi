package multi;

import com.mojang.blaze3d.platform.NativeImage;
import java.util.Map;
import multi.mixin.SpriteContentsAccess;
import multi.mixin.TextureAtlasAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;

public final class Atlas {
	private static Object uploaded;

	private Atlas() {
	}

	public static Object current() {
		return uploaded;
	}

	public static void sync(Minecraft mc) {
		if (!Native.ready()) return;
		TextureAtlas atlas;
		try {
			atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
		} catch (RuntimeException e) {
			return;
		}
		TextureAtlasAccess access = (TextureAtlasAccess) atlas;
		Map<Identifier, TextureAtlasSprite> sprites = access.multi$sprites();
		if (sprites == uploaded || sprites.isEmpty()) return;
		int width = 0, height = 0;
		for (TextureAtlasSprite sprite : sprites.values()) {
			float du = sprite.getU1() - sprite.getU0(), dv = sprite.getV1() - sprite.getV0();
			if (du <= 0f || dv <= 0f) continue;
			width = Math.max(width, Math.round(sprite.contents().width() / du));
			height = Math.max(height, Math.round(sprite.contents().height() / dv));
		}
		if (width <= 0 || height <= 0 || width > 16384 || height > 16384) return;
		Multi.LOG.info("multi: block atlas {}x{} (game reports {}x{}), {} sprites", width, height, access.multi$width(), access.multi$height(), sprites.size());
		int levels = Integer.MAX_VALUE;
		for (TextureAtlasSprite sprite : sprites.values()) levels = Math.min(levels, ((SpriteContentsAccess) sprite.contents()).multi$mips().length);
		levels = Math.max(1, Math.min(levels, 5));
		for (int level = 0; level < levels; level++) {
			int lw = width >> level, lh = height >> level;
			if (lw <= 0 || lh <= 0) {
				levels = level;
				break;
			}
		}
		for (int level = 0; level < levels; level++) {
			int lw = width >> level, lh = height >> level;
			int[] pixels = new int[lw * lh];
			for (TextureAtlasSprite sprite : sprites.values()) {
				NativeImage image = ((SpriteContentsAccess) sprite.contents()).multi$mips()[level];
				int sw = Math.min(sprite.contents().width() >> level, image.getWidth()), sh = Math.min(sprite.contents().height() >> level, image.getHeight());
				int x0 = Math.round(sprite.getU0() * width) >> level, y0 = Math.round(sprite.getV0() * height) >> level;
				if (sw <= 0 || sh <= 0 || x0 < 0 || y0 < 0 || x0 + sw > lw || y0 + sh > lh) continue;
				int pad = Math.max(0, Math.round(sprite.getU0() * width) - sprite.getX()) >> level;
				for (int y = -pad; y < sh + pad; y++) {
					int ty = y0 + y;
					if (ty < 0 || ty >= lh) continue;
					int srcY = Math.floorMod(y, sh);
					for (int x = -pad; x < sw + pad; x++) {
						int tx = x0 + x;
						if (tx < 0 || tx >= lw) continue;
						pixels[ty * lw + tx] = image.getPixel(Math.floorMod(x, sw), srcY);
					}
				}
			}
			Native.atlas(pixels, lw, lh, level, levels);
		}
		try (java.io.InputStream in = mc.getResourceManager().open(Identifier.withDefaultNamespace("textures/environment/clouds.png")); NativeImage image = NativeImage.read(in)) {
			int cw = image.getWidth(), ch = image.getHeight();
			int[] cloud = new int[cw * ch];
			for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) cloud[y * cw + x] = image.getPixel(x, y);
			Native.clouds(cloud, cw, ch);
		} catch (java.io.IOException | RuntimeException e) {
			Multi.LOG.warn("multi: no cloud texture", e);
		}
		uploaded = sprites;
	}
}
