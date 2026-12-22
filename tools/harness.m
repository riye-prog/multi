#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#import <ImageIO/ImageIO.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>

int mw_init(void *window);
void mw_show(int count);
void mw_atlas(const uint32_t *pixels, int w, int h, int level, int levels);
void mw_slot_begin(int slot, float ex, float ey, float ez, float yaw, float pitch, float fogEnd);
void mw_slot_mesh(int slot, const int32_t *data, int opaque, int trans, float ox, float oz);
void mw_slot_state(int slot, int state, float progress, int order);
int mw_pointer(float x, float y);
void mw_select(int slot);
int mw_snapshot(const char *path, int w, int h, float scale, int frames, float dt);
void mw_resize(int w, int h, float scale);
void mw_gui(int kind, const uint32_t *pixels, int w, int h, const int32_t *shape);
void mw_panorama(int face, const uint32_t *pixels, int size, float blur);
void mw_look(float gui, float spin);

static uint32_t *loadPng(NSString *path, int *w, int *h) {
	CGImageSourceRef src = CGImageSourceCreateWithURL((__bridge CFURLRef)[NSURL fileURLWithPath:path], NULL);
	CGImageRef img = src ? CGImageSourceCreateImageAtIndex(src, 0, NULL) : NULL;
	if (!img) {
		fprintf(stderr, "missing %s\n", path.UTF8String);
		return NULL;
	}
	*w = (int)CGImageGetWidth(img);
	*h = (int)CGImageGetHeight(img);
	uint32_t *px = calloc((size_t)*w * *h, 4);
	CGColorSpaceRef cs = CGImageGetColorSpace(img);
	if (CGColorSpaceGetModel(cs) != kCGColorSpaceModelRGB) cs = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
	CGContextRef c = CGBitmapContextCreate(px, *w, *h, 8, *w * 4, cs, kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
	CGContextDrawImage(c, CGRectMake(0, 0, *w, *h), img);
	CGContextRelease(c);
	for (int i = 0; i < *w * *h; i++) {
		uint32_t v = px[i], a = v >> 24;
		if (!a || a == 255) continue;
		uint32_t r = ((v >> 16) & 255) * 255 / a, g = ((v >> 8) & 255) * 255 / a, b = (v & 255) * 255 / a;
		px[i] = a << 24 | (r > 255 ? 255 : r) << 16 | (g > 255 ? 255 : g) << 8 | (b > 255 ? 255 : b);
	}
	return px;
}

static void loadSkin(NSString *dir, float blur) {
	NSArray *names = @[@"gui/sprites/widget/slot_frame", @"gui/sprites/hud/hotbar_selection", @"gui/sprites/widget/locked_button", @"gui/sprites/world_list/join", @"gui/sprites/hud/experience_bar_background", @"gui/sprites/hud/experience_bar_progress", @"item/ender_eye", @"block/dirt", @"gui/menu_background", @"gui/menu_list_background"];
	int32_t shapes[10][6] = {{80, 80, 3, 3, 3, 3}, {24, 23, 4, 4, 4, 3}, {20, 20}, {32, 32}, {182, 5}, {182, 5}, {16, 16}, {16, 16}, {16, 16}, {16, 16}};
	for (int i = 0; i < 10; i++) {
		int w, h;
		uint32_t *px = loadPng([NSString stringWithFormat:@"%@/assets/minecraft/textures/%@.png", dir, names[i]], &w, &h);
		if (px) mw_gui(i, px, w, h, shapes[i]);
		free(px);
	}
	int order[6] = {1, 3, 5, 4, 0, 2};
	for (int f = 0; f < 6; f++) {
		int w, h;
		uint32_t *px = loadPng([NSString stringWithFormat:@"%@/pano_%d.png", dir, order[f]], &w, &h);
		if (px) mw_panorama(f, px, w, blur);
		free(px);
	}
}

typedef struct { int16_t x, y, z; uint16_t flags; uint16_t u, v; uint32_t color; } Vtx;

static int heightOf(int x, int z, int seed) {
	float v = 0, a = 1, f = 0.03f;
	for (int o = 0; o < 4; o++) {
		v += a * sinf(x * f + seed * 1.7f + o * 2.1f) * cosf(z * f * 1.13f + seed * 0.9f + o * 1.3f);
		a *= 0.5f;
		f *= 2.03f;
	}
	return (int)(v * 7.0f) - 3;
}

static int quad(Vtx *o, float x0, float y0, float z0, float ax, float ay, float az, float bx, float by, float bz, int tile, uint32_t c) {
	float xs[4] = {x0, x0 + ax, x0 + ax + bx, x0 + bx}, ys[4] = {y0, y0 + ay, y0 + ay + by, y0 + by}, zs[4] = {z0, z0 + az, z0 + az + bz, z0 + bz};
	float us[4] = {0, 1, 1, 0}, vs[4] = {1, 1, 0, 0};
	for (int i = 0; i < 8; i++) {
		int k = i < 4 ? i : 7 - i;
		o[i] = (Vtx){(int16_t)(xs[k] * 128), (int16_t)(ys[k] * 128), (int16_t)(zs[k] * 128), 0, (uint16_t)((tile + us[k]) * 16383.75f), (uint16_t)(vs[k] * 65535), c};
	}
	return 2;
}

static void loadBlocks(NSString *dir) {
	uint32_t atlas[64 * 16];
	NSArray *names = @[@"grass_block_top", @"grass_block_side", @"dirt", @"sand"];
	for (int i = 0; i < 64 * 16; i++) atlas[i] = 0xFFFFFFFF;
	for (int t = 0; dir && t < 4; t++) {
		int w, h;
		uint32_t *px = loadPng([NSString stringWithFormat:@"%@/assets/minecraft/textures/block/%@.png", dir, names[t]], &w, &h);
		if (px && w == 16) for (int y = 0; y < 16; y++) memcpy(atlas + y * 64 + t * 16, px + y * 16, 64);
		free(px);
	}
	mw_atlas(atlas, 64, 16, 0, 1);
}

int main(int argc, char **argv) {
	@autoreleasepool {
		const char *out = argc > 1 ? argv[1] : "/tmp/wall.png";
		int count = argc > 2 ? atoi(argv[2]) : 4;
		int mode = argc > 3 ? atoi(argv[3]) : 0;
		int width = argc > 5 ? atoi(argv[5]) : 1708, height = argc > 6 ? atoi(argv[6]) : 960;
		float gui = argc > 7 ? atof(argv[7]) : 4, blur = argc > 8 ? atof(argv[8]) : 5, spin = argc > 9 ? atof(argv[9]) : 0;
		if (!mw_init(NULL)) return 1;
		loadBlocks(argc > 4 ? [NSString stringWithUTF8String:argv[4]] : nil);
		if (argc > 4) loadSkin([NSString stringWithUTF8String:argv[4]], blur);
		mw_look(gui, spin);
		mw_resize(width, height, 2.0f);
		mw_show(count);
		for (int s = 0; s < count; s++) {
			int state = s == 1 ? 3 : (s == count - 1 || s == count - 2 ? 1 : 2);
			mw_slot_state(s, state, state == 1 ? (s == count - 1 ? 0.12f : 0.62f) : 1.0f, s == 1 ? 1 : 0);
			if (s == count - 1) continue;
			mw_slot_begin(s, 0.5f, heightOf(0, 0, s) + 2.62f, 0.5f, 0, 0, 80);
			for (int cz = -5; cz < 5; cz++) for (int cx = -5; cx < 5; cx++) {
				if (state == 1 && cx * cx + cz * cz > 9) continue;
				Vtx *v = malloc(sizeof(Vtx) * 8 * 256 * 40);
				int n = 0;
				for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
					int wx = cx * 16 + x, wz = cz * 16 + z;
					int hh = heightOf(wx, wz, s);
					int sandy = hh < -6;
					n += quad(v + n * 4, wx, hh + 1, wz, 1, 0, 0, 0, 0, 1, sandy ? 3 : 0, sandy ? 0xFFFFFFFF : 0xFF5EBE8E);
					int hx = heightOf(wx + 1, wz, s), hz = heightOf(wx, wz + 1, s);
					for (int y = (hh < hx ? hh : hx) + 1, t = hh > hx ? hh : hx; y <= t; y++) n += quad(v + n * 4, wx + 1, y, wz, 0, 0, 1, 0, 1, 0, t < -6 ? 3 : (y == t ? 1 : 2), 0xFF999999);
					for (int y = (hh < hz ? hh : hz) + 1, t = hh > hz ? hh : hz; y <= t; y++) n += quad(v + n * 4, wx, y, wz + 1, 1, 0, 0, 0, 1, 0, t < -6 ? 3 : (y == t ? 1 : 2), 0xFFCCCCCC);
				}
				mw_slot_mesh(s, (const int32_t *)v, n, 0, 0, 0);
				free(v);
			}
		}
		if (mode >= 1) {
			mw_snapshot(out, width, height, 2.0f, 140, 0.016f);
			mw_pointer(0.3f, 0.3f);
		}
		if (mode >= 2) mw_select(0);
		return mw_snapshot(out, width, height, 2.0f, mode >= 2 ? mode : 140, 0.016f) ? 0 : 2;
	}
}
