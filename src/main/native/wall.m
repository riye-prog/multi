#include <dlfcn.h>
#include <stdatomic.h>
#import <AppKit/AppKit.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#import <AVFoundation/AVFoundation.h>
#import <ImageIO/ImageIO.h>
#import <simd/simd.h>
#import <pthread.h>
#import <pthread/qos.h>

#define MW_EXPORT __attribute__((visibility("default")))
#define MAX_SLOTS 32
#define SOUND_KINDS 5
#define PLAYERS 8
#define FADE_OUT 0.45
#define FADE_IN 0.16

typedef struct {
	int16_t x, y, z;
	uint16_t flags;
	uint16_t u, v;
	uint32_t color;
} Vtx;

typedef struct {
	simd_float4x4 vp;
	simd_float4x4 inv;
	simd_float4 eye;
	simd_float4 fog;
	simd_float4 sky;
	simd_float4 cloud;
	simd_float4 cloudColor;
	simd_float4 fogDist;
} PreviewUniforms;

typedef struct {
	simd_float4 dst;
	simd_float4 src;
	simd_float4 border;
	simd_float4 crop;
	simd_float4 tint;
	simd_float4 view;
} QuadUniforms;

typedef struct {
	simd_float4 right;
	simd_float4 up;
	simd_float4 forward;
} PanoramaUniforms;

enum { GUI_FRAME, GUI_SELECTION, GUI_LOCK, GUI_JOIN, GUI_BAR_BACK, GUI_BAR_FILL, GUI_EYE, GUI_DIRT, GUI_MENU, GUI_LIST, GUI_COUNT };
enum { QUAD_STRETCH, QUAD_NINE, QUAD_TILE, QUAD_IMAGE, QUAD_SOLID };

typedef struct {
	int w, h, l, t, r, b;
} GuiShape;

@interface MWMesh : NSObject {
@public
	id<MTLBuffer> buffer;
	int opaque, trans;
	simd_float4 off;
	simd_float3 low, high;
}
@end

@implementation MWMesh
@end

@interface MWSlot : NSObject {
@public
	float eyeX, eyeY, eyeZ, yawDeg, pitchDeg, fogEnd;
	float env[20];
	int hasGrid, needsRender, chunks;
	NSMutableArray<MWMesh *> *meshes;
	id<MTLTexture> tex;
	int texW, texH;
	int state, order;
	float progress;
	float hover, hoverV, press, pressV, lock, lockV, gen, genV, appear, appearV, zoom, zoomV, alpha, alphaV, prog, has, hasV, yaw, yawV;
	double appearAt, fedAt;
	int live;
	float goalX, goalY, goalZ, goalYaw, goalPitch, goalFov, fov, pace;
	float cx, cy, hw, hh;
}
@end

@implementation MWSlot
@end

@interface MWView : NSView
@end

@implementation MWView
- (CALayer *)makeBackingLayer {
	return [CAMetalLayer layer];
}
- (BOOL)wantsUpdateLayer {
	return YES;
}
- (NSView *)hitTest:(NSPoint)point {
	return nil;
}
- (BOOL)acceptsFirstResponder {
	return NO;
}
- (BOOL)isOpaque {
	return YES;
}
@end

static struct {
	pthread_mutex_t mu;
	pthread_cond_t cv;
	pthread_t thread;
	int running, visible, dirty, inited, headless, showGeneration;
	int pxW, pxH, count, selected, hovered, pressed, warm;
	float scale, volume, fov, gui, spin, unit, margin;
	int winding;
	double last, epoch;
	float pointerX, pointerY;
} G = {PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER};

static MWSlot *slots[MAX_SLOTS];
static MWView *view;
static CAMetalLayer *layer;
static id<MTLDevice> device;
static id<MTLCommandQueue> queue;
static id<MTLRenderPipelineState> terrainPipe, transPipe, skyPipe, quadPipe, panoramaPipe, blurPipe;
static id<MTLTexture> atlasTex, cloudTex;
static id<MTLBuffer> quadIndex;
static id<MTLSamplerState> atlasSampler;
#define MAX_QUADS 98304
static id<MTLDepthStencilState> depthWrite, depthRead;
static id<MTLSamplerState> softSampler, pixelSampler;
static id<MTLTexture> guiTex[GUI_COUNT];
static GuiShape guiShape[GUI_COUNT];
static id<MTLTexture> panoramaTex;
static id<MTLTexture> msaaColor, msaaDepth, blankTex;
static int msaaW, msaaH;
static AVAudioEngine *engine;
static AVAudioPlayerNode *players[PLAYERS];
static AVAudioUnitVarispeed *speeds[PLAYERS];
static AVAudioPCMBuffer *sounds[SOUND_KINDS];
static int nextPlayer;
static int audioGeneration;

static NSString *const shaderSource = @
"#include <metal_stdlib>\n"
"using namespace metal;\n"
"struct Vtx { short x; short y; short z; ushort flags; ushort u; ushort v; uint color; };\n"
"struct PU { float4x4 vp; float4x4 inv; float4 eye; float4 fog; float4 sky; float4 cloud; float4 cloudColor; float4 fogDist; };\n"
"struct PV { float4 pos [[position]]; float2 uv [[centroid_perspective]]; float4 color; float3 rel; uint cut [[flat]]; };\n"
"vertex PV terrainVertex(uint vid [[vertex_id]], const device Vtx *vtx [[buffer(0)]], constant PU &u [[buffer(1)]], constant float4 &off [[buffer(2)]]) {\n"
"	Vtx v = vtx[vid];\n"
"	float3 p = float3(float(v.x), float(v.y), float(v.z)) / 128.0 + off.xyz;\n"
"	PV o;\n"
"	o.pos = u.vp * float4(p, 1.0);\n"
"	o.uv = float2(float(v.u), float(v.v)) / 65535.0;\n"
"	o.color = float4(float(v.color & 255u), float((v.color >> 8) & 255u), float((v.color >> 16) & 255u), float((v.color >> 24) & 255u)) / 255.0;\n"
"	o.rel = p - u.eye.xyz;\n"
"	o.cut = uint(v.flags);\n"
"	return o;\n"
"}\n"
"static float2 corner(uint vid) { const float2 c[6] = { float2(0,0), float2(1,0), float2(0,1), float2(1,0), float2(1,1), float2(0,1) }; return c[vid]; }\n"
"static float lin(float d, float a, float b) { return d <= a ? 0.0 : (d >= b ? 1.0 : (d - a) / (b - a)); }\n"
"static float4 sampleNearest(texture2d<float> t, sampler s, float2 uv) {\n"
"	float2 px = 1.0 / float2(float(t.get_width()), float(t.get_height()));\n"
"	float2 du = dfdx(uv); float2 dv = dfdy(uv);\n"
"	float2 tss = max(sqrt(du * du + dv * dv), float2(1e-9));\n"
"	float2 tc = uv / px;\n"
"	float2 center = round(tc) - 0.5;\n"
"	float2 o = tc - center;\n"
"	o = clamp((o - 0.5) * px / tss + 0.5, 0.0, 1.0);\n"
"	return t.sample(s, (center + o) * px, gradient2d(du, dv));\n"
"}\n"
"static float fogValue(float3 rel, constant PU &u) {\n"
"	return max(lin(length(rel), u.fogDist.x, u.fogDist.y), lin(max(length(rel.xz), abs(rel.y)), u.fogDist.z, u.fogDist.w));\n"
"}\n"
"fragment float4 terrainFragment(PV in [[stage_in]], constant PU &u [[buffer(1)]], texture2d<float> atlas [[texture(0)]], sampler s [[sampler(0)]]) {\n"
"	float4 t = sampleNearest(atlas, s, in.uv) * in.color;\n"
"	if (in.cut == 1u && t.a < 0.5) discard_fragment();\n"
"	return float4(mix(t.rgb, u.fog.xyz, fogValue(in.rel, u)), 1.0);\n"
"}\n"
"fragment float4 transFragment(PV in [[stage_in]], constant PU &u [[buffer(1)]], texture2d<float> atlas [[texture(0)]], sampler s [[sampler(0)]]) {\n"
"	float4 t = sampleNearest(atlas, s, in.uv) * in.color;\n"
"	if (t.a < 0.004) discard_fragment();\n"
"	return float4(mix(t.rgb, u.fog.xyz, fogValue(in.rel, u)) * t.a, t.a);\n"
"}\n"
"struct SV { float4 pos [[position]]; float2 uv; };\n"
"vertex SV skyVertex(uint vid [[vertex_id]]) {\n"
"	float2 c = float2(float((vid << 1u) & 2u), float(vid & 2u));\n"
"	SV o; o.uv = c; o.pos = float4(c * 2.0 - 1.0, 1.0, 1.0); return o;\n"
"}\n"
"static float cloudAt(texture2d<float> clouds, sampler s, float2 cell) {\n"
"	return step(0.5, clouds.sample(s, fract(cell / 256.0) + 0.5 / 256.0, level(0.0)).a);\n"
"}\n"
"fragment float4 skyFragment(SV in [[stage_in]], constant PU &u [[buffer(1)]], texture2d<float> clouds [[texture(1)]], sampler s [[sampler(0)]]) {\n"
"	float2 ndc = in.uv * 2.0 - 1.0;\n"
"	float4 p0 = u.inv * float4(ndc, 0.2, 1.0);\n"
"	float4 p1 = u.inv * float4(ndc, 0.9, 1.0);\n"
"	float3 dir = normalize(p1.xyz / p1.w - p0.xyz / p0.w);\n"
"	float f = 1.0;\n"
"	if (dir.y > 0.0001) {\n"
"		float d = 16.0 / dir.y;\n"
"		f = max(lin(d, 0.0, u.sky.w), step(u.sky.w, d * length(dir.xz)));\n"
"	}\n"
"	float3 col = mix(u.sky.xyz, u.fog.xyz, f);\n"
"	float h = u.cloud.y - u.eye.y;\n"
"	if (u.cloud.w > 0.5 && dir.y > 0.002 && h > 0.0) {\n"
"		float t = h / dir.y;\n"
"		float2 w = u.eye.xz + u.cloud.xz + dir.xz * t;\n"
"		float2 cell = floor(w / 12.0);\n"
"		float hit = cloudAt(clouds, s, cell);\n"
"		float shade = u.cloud.w > 1.5 ? 0.7 : 1.0;\n"
"		if (u.cloud.w > 1.5 && hit < 0.5) {\n"
"			float t1 = (h + 4.0) / dir.y;\n"
"			float2 rd = dir.xz;\n"
"			float2 stp = sign(rd);\n"
"			float2 inv = 1.0 / max(abs(rd), float2(1e-6));\n"
"			float2 next = (cell + max(stp, 0.0)) * 12.0;\n"
"			float2 tmax = t + abs(next - w) * inv;\n"
"			for (int i = 0; i < 24; i++) {\n"
"				bool xs = tmax.x < tmax.y;\n"
"				float tc = xs ? tmax.x : tmax.y;\n"
"				if (tc > t1) break;\n"
"				if (xs) { cell.x += stp.x; tmax.x += 12.0 * inv.x; } else { cell.y += stp.y; tmax.y += 12.0 * inv.y; }\n"
"				if (cloudAt(clouds, s, cell) > 0.5) { hit = 1.0; t = tc; shade = xs ? 0.9 : 0.8; break; }\n"
"			}\n"
"		}\n"
"		float a = u.cloudColor.a * (1.0 - lin(t, 0.0, u.fog.w)) * hit;\n"
"		col = mix(col, u.cloudColor.rgb * shade, a);\n"
"	}\n"
"	return float4(col, 1.0);\n"
"}\n"
"struct Quad { float4 dst; float4 src; float4 border; float4 crop; float4 tint; float4 view; };\n"
"struct QV { float4 pos [[position]]; float2 p; };\n"
"vertex QV quadVertex(uint vid [[vertex_id]], constant Quad &k [[buffer(0)]]) {\n"
"	float2 c = corner(vid);\n"
"	float2 size = k.dst.zw - k.dst.xy;\n"
"	float2 px = k.dst.xy + c * size;\n"
"	QV o; o.p = c * size;\n"
"	o.pos = float4(px.x / k.view.x * 2.0 - 1.0, 1.0 - px.y / k.view.y * 2.0, 0.0, 1.0);\n"
"	return o;\n"
"}\n"
"static float slice(float x, float size, float tex, float lo, float hi) {\n"
"	if (x < lo) return x;\n"
"	if (x >= size - hi) return tex - (size - x);\n"
"	return lo + fmod(x - lo, max(tex - lo - hi, 1.0));\n"
"}\n"
"fragment float4 quadFragment(QV in [[stage_in]], constant Quad &k [[buffer(0)]], texture2d<float> tex [[texture(0)]], sampler pixel [[sampler(0)]], sampler soft [[sampler(1)]]) {\n"
"	float2 size = k.dst.zw - k.dst.xy;\n"
"	float2 lp = in.p / k.src.z;\n"
"	float2 ls = size / k.src.z;\n"
"	int mode = int(k.src.w + 0.5);\n"
"	if (any(lp < k.crop.xy) || any(lp >= ls - k.crop.zw) || lp.x >= k.view.z) discard_fragment();\n"
"	float4 c = float4(1.0);\n"
"	if (mode == 0) c = tex.sample(pixel, in.p / size, level(0.0));\n"
"	else if (mode == 1) c = tex.sample(pixel, float2(slice(lp.x, ls.x, k.src.x, k.border.x, k.border.z), slice(lp.y, ls.y, k.src.y, k.border.y, k.border.w)) / k.src.xy, level(0.0));\n"
"	else if (mode == 2) c = tex.sample(pixel, fract(lp / k.src.xy), level(0.0));\n"
"	else if (mode == 3) {\n"
"		float2 uv = in.p / size;\n"
"		float shown = size.x / size.y, have = float(tex.get_width()) / float(tex.get_height());\n"
"		uv.x = 0.5 + (uv.x - 0.5) * min(1.0, shown / have);\n"
"		c = float4(tex.sample(soft, uv).rgb, 1.0);\n"
"	}\n"
"	float a = c.a * k.tint.a;\n"
"	return float4(c.rgb * k.tint.rgb * a, a);\n"
"}\n"
"struct KV { float4 pos [[position]]; float2 uv; };\n"
"vertex KV fullVertex(uint vid [[vertex_id]]) {\n"
"	float2 c = float2(float((vid << 1u) & 2u), float(vid & 2u));\n"
"	KV o; o.uv = c; o.pos = float4(c * 2.0 - 1.0, 0.0, 1.0); return o;\n"
"}\n"
"struct Pano { float4 right; float4 up; float4 forward; };\n"
"fragment float4 panoramaFragment(KV in [[stage_in]], constant Pano &k [[buffer(0)]], texturecube<float> tex [[texture(0)]], sampler soft [[sampler(0)]]) {\n"
"	float2 n = in.uv * 2.0 - 1.0;\n"
"	return float4(tex.sample(soft, k.right.xyz * n.x + k.up.xyz * n.y + k.forward.xyz, level(0.0)).rgb, 1.0);\n"
"}\n"
"static float3 faceRay(int face, float2 c) {\n"
"	if (face == 0) return float3(1.0, -c.y, -c.x);\n"
"	if (face == 1) return float3(-1.0, -c.y, c.x);\n"
"	if (face == 2) return float3(c.x, 1.0, c.y);\n"
"	if (face == 3) return float3(c.x, -1.0, -c.y);\n"
"	if (face == 4) return float3(c.x, -c.y, 1.0);\n"
"	return float3(-c.x, -c.y, -1.0);\n"
"}\n"
"fragment float4 blurFragment(KV in [[stage_in]], constant float4 &k [[buffer(0)]], texturecube<float> tex [[texture(0)]], sampler soft [[sampler(0)]]) {\n"
"	float2 c = float2(in.uv.x, 1.0 - in.uv.y) * 2.0 - 1.0;\n"
"	float3 dir = normalize(faceRay(int(k.x + 0.5), c));\n"
"	float3 side = normalize(cross(dir, abs(dir.y) < 0.9 ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));\n"
"	float3 top = cross(side, dir);\n"
"	float3 sum = float3(0.0);\n"
"	for (int i = 0; i < 96; i++) {\n"
"		float u = (float(i) + 0.5) / 96.0;\n"
"		float r = k.y * sqrt(-2.0 * log(1.0 - u * 0.985));\n"
"		float t = float(i) * 2.39996323;\n"
"		sum += tex.sample(soft, dir + (side * cos(t) + top * sin(t)) * r, level(k.z)).rgb;\n"
"	}\n"
"	return float4(sum / 96.0, 1.0);\n"
"}\n";

static void spring(float *x, float *v, float target, float k, float d, float dt) {
	float left = dt;
	while (left > 0.0f) {
		float s = left > 0.004f ? 0.004f : left;
		float acc = -k * (*x - target) - d * (*v);
		*v += acc * s;
		*x += *v * s;
		left -= s;
	}
}

static int settled(float x, float v, float target) {
	return fabsf(x - target) < 0.0015f && fabsf(v) < 0.01f;
}

static simd_float4x4 perspective(float fovy, float aspect, float n, float f) {
	float t = 1.0f / tanf(fovy * 0.5f);
	simd_float4x4 m = {{{t / aspect, 0, 0, 0}, {0, t, 0, 0}, {0, 0, f / (n - f), -1}, {0, 0, n * f / (n - f), 0}}};
	return m;
}

static simd_float4x4 lookAt(simd_float3 eye, simd_float3 at, simd_float3 up, simd_float3 *rightOut) {
	simd_float3 z = simd_normalize(eye - at);
	simd_float3 x = simd_normalize(simd_cross(up, z));
	simd_float3 y = simd_cross(z, x);
	if (rightOut) *rightOut = x;
	simd_float4x4 m = {{{x.x, y.x, z.x, 0}, {x.y, y.y, z.y, 0}, {x.z, y.z, z.z, 0}, {-simd_dot(x, eye), -simd_dot(y, eye), -simd_dot(z, eye), 1}}};
	return m;
}

static id<MTLRenderPipelineState> makePipeline(id<MTLLibrary> lib, NSString *vs, NSString *fs, MTLPixelFormat format, int samples, int depth, int blend) {
	MTLRenderPipelineDescriptor *d = [MTLRenderPipelineDescriptor new];
	d.vertexFunction = [lib newFunctionWithName:vs];
	d.fragmentFunction = [lib newFunctionWithName:fs];
	d.colorAttachments[0].pixelFormat = format;
	d.rasterSampleCount = samples;
	if (depth) d.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
	if (blend) {
		d.colorAttachments[0].blendingEnabled = YES;
		d.colorAttachments[0].rgbBlendOperation = MTLBlendOperationAdd;
		d.colorAttachments[0].alphaBlendOperation = MTLBlendOperationAdd;
		d.colorAttachments[0].sourceRGBBlendFactor = MTLBlendFactorOne;
		d.colorAttachments[0].sourceAlphaBlendFactor = MTLBlendFactorOne;
		d.colorAttachments[0].destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
		d.colorAttachments[0].destinationAlphaBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
	}
	NSError *err = nil;
	id<MTLRenderPipelineState> p = [device newRenderPipelineStateWithDescriptor:d error:&err];
	if (!p) NSLog(@"multi: pipeline %@ failed: %@", vs, err);
	return p;
}

static int setupMetal(void) {
	device = MTLCreateSystemDefaultDevice();
	if (!device) return 0;
	queue = [device newCommandQueue];
	NSError *err = nil;
	id<MTLLibrary> lib = [device newLibraryWithSource:shaderSource options:nil error:&err];
	if (!lib) {
		NSLog(@"multi: shader compile failed: %@", err);
		return 0;
	}
	terrainPipe = makePipeline(lib, @"terrainVertex", @"terrainFragment", MTLPixelFormatBGRA8Unorm, 4, 1, 0);
	transPipe = makePipeline(lib, @"terrainVertex", @"transFragment", MTLPixelFormatBGRA8Unorm, 4, 1, 1);
	skyPipe = makePipeline(lib, @"skyVertex", @"skyFragment", MTLPixelFormatBGRA8Unorm, 4, 1, 0);
	quadPipe = makePipeline(lib, @"quadVertex", @"quadFragment", MTLPixelFormatBGRA8Unorm, 1, 0, 1);
	panoramaPipe = makePipeline(lib, @"fullVertex", @"panoramaFragment", MTLPixelFormatBGRA8Unorm, 1, 0, 0);
	blurPipe = makePipeline(lib, @"fullVertex", @"blurFragment", MTLPixelFormatBGRA8Unorm, 1, 0, 0);
	if (!terrainPipe || !transPipe || !skyPipe || !quadPipe || !panoramaPipe || !blurPipe) return 0;
	MTLDepthStencilDescriptor *dd = [MTLDepthStencilDescriptor new];
	dd.depthCompareFunction = MTLCompareFunctionLessEqual;
	dd.depthWriteEnabled = YES;
	depthWrite = [device newDepthStencilStateWithDescriptor:dd];
	dd.depthWriteEnabled = NO;
	depthRead = [device newDepthStencilStateWithDescriptor:dd];
	MTLSamplerDescriptor *sd = [MTLSamplerDescriptor new];
	sd.minFilter = MTLSamplerMinMagFilterLinear;
	sd.magFilter = MTLSamplerMinMagFilterLinear;
	sd.mipFilter = MTLSamplerMipFilterLinear;
	sd.sAddressMode = MTLSamplerAddressModeClampToEdge;
	sd.tAddressMode = MTLSamplerAddressModeClampToEdge;
	softSampler = [device newSamplerStateWithDescriptor:sd];
	atlasSampler = [device newSamplerStateWithDescriptor:sd];
	sd.minFilter = MTLSamplerMinMagFilterNearest;
	sd.magFilter = MTLSamplerMinMagFilterNearest;
	sd.mipFilter = MTLSamplerMipFilterNotMipmapped;
	pixelSampler = [device newSamplerStateWithDescriptor:sd];
	uint32_t *idx = malloc(sizeof(uint32_t) * MAX_QUADS * 6);
	for (uint32_t q = 0; q < MAX_QUADS; q++) {
		uint32_t *o = idx + q * 6, b = q * 4;
		o[0] = b; o[1] = b + 1; o[2] = b + 2; o[3] = b; o[4] = b + 2; o[5] = b + 3;
	}
	quadIndex = [device newBufferWithBytes:idx length:sizeof(uint32_t) * MAX_QUADS * 6 options:MTLResourceStorageModeShared];
	free(idx);
	MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:1 height:1 mipmapped:NO];
	blankTex = [device newTextureWithDescriptor:td];
	uint32_t zero = 0;
	[blankTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:&zero bytesPerRow:4];
	uint32_t white = 0xFFFFFFFF;
	atlasTex = [device newTextureWithDescriptor:td];
	cloudTex = blankTex;
	[atlasTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:&white bytesPerRow:4];
	return 1;
}

static void synth(float *o, int n, double sr, double f0, double f1, double tauPitch, double tauAmp, double attack, double h2, double gain) {
	double phase = 0.0;
	for (int i = 0; i < n; i++) {
		double t = i / sr;
		double f = f1 + (f0 - f1) * exp(-t / tauPitch);
		phase += 2.0 * M_PI * f / sr;
		double env = (1.0 - exp(-t / attack)) * exp(-t / tauAmp);
		double s = sin(phase) + h2 * sin(2.0 * phase) * exp(-t / (tauAmp * 0.5));
		o[i] += (float)(tanh(s * env * 1.15) * gain);
	}
}

static AVAudioPCMBuffer *makeSound(AVAudioFormat *format, int kind) {
	double sr = format.sampleRate;
	int n = (int)(sr * 0.32);
	AVAudioPCMBuffer *buf = [[AVAudioPCMBuffer alloc] initWithPCMFormat:format frameCapacity:n];
	buf.frameLength = n;
	float *o = buf.floatChannelData[0];
	memset(o, 0, sizeof(float) * n);
	if (kind == 0) {
		synth(o, n, sr, 1320, 392, 0.011, 0.058, 0.0016, 0.14, 0.62);
		synth(o, n, sr, 300, 98, 0.022, 0.075, 0.003, 0.0, 0.34);
		synth(o, n, sr, 2100, 1176, 0.006, 0.020, 0.001, 0.0, 0.10);
	} else if (kind == 1) {
		synth(o, n, sr, 1760, 587, 0.010, 0.046, 0.0016, 0.12, 0.50);
		synth(o, n, sr, 2640, 1174, 0.008, 0.060, 0.002, 0.0, 0.12);
		synth(o, n, sr, 330, 147, 0.020, 0.050, 0.003, 0.0, 0.20);
	} else if (kind == 2) {
		synth(o, n, sr, 880, 294, 0.014, 0.050, 0.002, 0.10, 0.46);
		synth(o, n, sr, 220, 98, 0.020, 0.060, 0.003, 0.0, 0.22);
	} else if (kind == 3) {
		synth(o, n, sr, 1568, 784, 0.008, 0.026, 0.0014, 0.08, 0.22);
	} else {
		synth(o, n, sr, 2093, 1568, 0.004, 0.012, 0.001, 0.0, 0.07);
	}
	double lp = 0.0;
	double k = 1.0 - exp(-2.0 * M_PI * 6500.0 / sr);
	for (int i = 0; i < n; i++) {
		lp += k * (o[i] - lp);
		o[i] = (float)lp;
	}
	int fade = (int)(sr * 0.01);
	for (int i = 0; i < fade; i++) o[n - 1 - i] *= (float)i / fade;
	return buf;
}

static void setupAudio(void) {
	engine = [AVAudioEngine new];
	AVAudioFormat *format = [[AVAudioFormat alloc] initStandardFormatWithSampleRate:48000 channels:1];
	for (int i = 0; i < PLAYERS; i++) {
		players[i] = [AVAudioPlayerNode new];
		speeds[i] = [AVAudioUnitVarispeed new];
		[engine attachNode:players[i]];
		[engine attachNode:speeds[i]];
		[engine connect:players[i] to:speeds[i] format:format];
		[engine connect:speeds[i] to:engine.mainMixerNode format:format];
	}
	for (int k = 0; k < SOUND_KINDS; k++) sounds[k] = makeSound(format, k);
	[engine prepare];
}

static void startAudio(void) {
	audioGeneration++;
	if (!engine || engine.isRunning) return;
	NSError *err = nil;
	if (![engine startAndReturnError:&err]) NSLog(@"multi: audio start failed: %@", err);
}

static void stopAudioLater(void) {
	int gen = ++audioGeneration;
	dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.5 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
		if (gen == audioGeneration && engine.isRunning) {
			for (int i = 0; i < PLAYERS; i++) [players[i] stop];
			[engine pause];
		}
	});
}

static void wake(void) {
	G.dirty = 1;
	pthread_cond_signal(&G.cv);
}

static void layoutSlots(int W, int H) {
	int n = G.count;
	float gs = G.gui >= 1.0f ? floorf(G.gui) : fmaxf(1.0f, floorf(fminf(W / 320.0f, H / 240.0f)));
	float band = 12.0f * gs, pad = 11.0f * gs, gap = 10.0f * gs, side = 16.0f * gs;
	float aspect = 1.6f;
	G.margin = band;
	if (n <= 0) return;
	float areaW = W - 2 * side, areaH = H - 2 * (band + pad);
	int bestC = 1;
	float bestW = 0;
	for (int pass = 0; pass < 2; pass++) {
		bestW = 0;
		for (int c = 1; c <= n; c++) {
			int rows = (n + c - 1) / c;
			float w = (areaW - (c - 1) * gap) / c;
			float h = (areaH - (rows - 1) * gap) / rows;
			float tw = fminf(w, h * aspect);
			if (tw > bestW + 0.5f) {
				bestW = tw;
				bestC = c;
			}
		}
		G.unit = fmaxf(1.0f, fminf(gs, floorf(bestW / 150.0f)));
		if (pass == 0) gap = fmaxf(10.0f * G.unit, 4.0f * gs);
	}
	int rows = (n + bestC - 1) / bestC;
	float tw = fmaxf(16.0f, floorf(bestW)), th = fmaxf(10.0f, floorf(bestW / aspect));
	float gridH = rows * th + (rows - 1) * gap;
	for (int i = 0; i < n; i++) {
		int row = i / bestC, col = i % bestC;
		int inRow = (row == rows - 1) ? n - row * bestC : bestC;
		float rowW = inRow * tw + (inRow - 1) * gap;
		MWSlot *s = slots[i];
		s->hw = tw * 0.5f;
		s->hh = th * 0.5f;
		s->cx = roundf((W - rowW) * 0.5f + col * (tw + gap)) + s->hw;
		s->cy = roundf((H - gridH) * 0.5f + row * (th + gap)) + s->hh;
	}
}

static void ensureTargets(int w, int h) {
	if (msaaColor && msaaW == w && msaaH == h) return;
	MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
	td.textureType = MTLTextureType2DMultisample;
	td.sampleCount = 4;
	td.usage = MTLTextureUsageRenderTarget;
	td.storageMode = MTLStorageModeMemoryless;
	msaaColor = [device newTextureWithDescriptor:td];
	td.pixelFormat = MTLPixelFormatDepth32Float;
	msaaDepth = [device newTextureWithDescriptor:td];
	msaaW = w;
	msaaH = h;
}

static PreviewUniforms previewUniforms(MWSlot *s) {
	float aspect = (float)s->texW / (float)s->texH;
	float fov = (s->live ? s->fov : G.fov) * (float)M_PI / 180.0f;
	float yaw = (s->yawDeg) * (float)M_PI / 180.0f + s->yaw;
	float pitch = s->pitchDeg * (float)M_PI / 180.0f;
	simd_float3 eye = {s->eyeX, s->eyeY, s->eyeZ};
	simd_float3 dir = {-sinf(yaw) * cosf(pitch), -sinf(pitch), cosf(yaw) * cosf(pitch)};
	simd_float4x4 v = lookAt(eye, eye + dir, (simd_float3){0, 1, 0}, NULL);
	simd_float4x4 p = perspective(fov, aspect, 0.05f, 1024.0f);
	PreviewUniforms u;
	u.vp = simd_mul(p, v);
	u.inv = simd_inverse(u.vp);
	u.eye = (simd_float4){eye.x, eye.y, eye.z, 0};
	u.fog = (simd_float4){s->env[3], s->env[4], s->env[5], s->env[18]};
	u.sky = (simd_float4){s->env[0], s->env[1], s->env[2], s->env[17]};
	u.cloud = (simd_float4){s->env[6], s->env[8], s->env[7], s->env[19]};
	u.cloudColor = (simd_float4){s->env[9], s->env[10], s->env[11], s->env[12]};
	u.fogDist = (simd_float4){s->env[13], s->env[14], s->env[15], s->env[16]};
	return u;
}

static int outside(const simd_float4 *planes, simd_float3 low, simd_float3 high) {
	for (int i = 0; i < 5; i++) {
		simd_float4 p = planes[i];
		if (p.x * (p.x > 0 ? high.x : low.x) + p.y * (p.y > 0 ? high.y : low.y) + p.z * (p.z > 0 ? high.z : low.z) + p.w < 0) return 1;
	}
	return 0;
}

static NSArray<MWMesh *> *inView(NSArray<MWMesh *> *meshes, simd_float4x4 vp) {
	simd_float4x4 r = simd_transpose(vp);
	simd_float4 planes[5] = {r.columns[3] + r.columns[0], r.columns[3] - r.columns[0], r.columns[3] + r.columns[1], r.columns[3] - r.columns[1], r.columns[3]};
	NSMutableArray<MWMesh *> *shown = [NSMutableArray arrayWithCapacity:meshes.count];
	for (MWMesh *m in meshes) if (!outside(planes, m->low, m->high)) [shown addObject:m];
	return shown;
}

static void renderPreview(id<MTLCommandBuffer> cb, id<MTLTexture> tex, PreviewUniforms u, NSArray<MWMesh *> *all, id<MTLTexture> atlas, int mips) {
	NSArray<MWMesh *> *meshes = inView(all, u.vp);
	ensureTargets((int)tex.width, (int)tex.height);
	MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor new];
	rp.colorAttachments[0].texture = msaaColor;
	rp.colorAttachments[0].resolveTexture = tex;
	rp.colorAttachments[0].loadAction = MTLLoadActionClear;
	rp.colorAttachments[0].storeAction = MTLStoreActionMultisampleResolve;
	rp.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
	rp.depthAttachment.texture = msaaDepth;
	rp.depthAttachment.loadAction = MTLLoadActionClear;
	rp.depthAttachment.storeAction = MTLStoreActionDontCare;
	rp.depthAttachment.clearDepth = 1.0;
	id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:rp];
	if (all.count > 0) {
		[enc setCullMode:MTLCullModeNone];
		[enc setRenderPipelineState:skyPipe];
		[enc setDepthStencilState:depthRead];
		[enc setFragmentBytes:&u length:sizeof(u) atIndex:1];
		[enc setFragmentTexture:cloudTex atIndex:1];
		[enc setFragmentSamplerState:atlasSampler atIndex:0];
		[enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
		[enc setVertexBytes:&u length:sizeof(u) atIndex:1];
		[enc setFragmentTexture:atlas atIndex:0];
		[enc setFragmentSamplerState:atlasSampler atIndex:0];
		[enc setRenderPipelineState:terrainPipe];
		[enc setDepthStencilState:depthWrite];
		[enc setFrontFacingWinding:G.winding ? MTLWindingClockwise : MTLWindingCounterClockwise];
		[enc setCullMode:MTLCullModeBack];
		for (MWMesh *m in meshes) {
			if (m->opaque <= 0) continue;
			[enc setVertexBytes:&m->off length:sizeof(m->off) atIndex:2];
			[enc setVertexBuffer:m->buffer offset:0 atIndex:0];
			[enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:m->opaque * 6 indexType:MTLIndexTypeUInt32 indexBuffer:quadIndex indexBufferOffset:0];
		}
		[enc setRenderPipelineState:transPipe];
		[enc setDepthStencilState:depthRead];
		simd_float4 eye = u.eye;
		NSArray<MWMesh *> *sorted = [meshes sortedArrayUsingComparator:^NSComparisonResult(MWMesh *a, MWMesh *b) {
			float ax = a->off.x + 8.0f - eye.x, az = a->off.z + 8.0f - eye.z, bx = b->off.x + 8.0f - eye.x, bz = b->off.z + 8.0f - eye.z;
			float da = ax * ax + az * az, db = bx * bx + bz * bz;
			return da > db ? NSOrderedAscending : (da < db ? NSOrderedDescending : NSOrderedSame);
		}];
		for (MWMesh *m in sorted) {
			if (m->trans <= 0) continue;
			[enc setVertexBytes:&m->off length:sizeof(m->off) atIndex:2];
			[enc setVertexBuffer:m->buffer offset:(NSUInteger)m->opaque * 4 * sizeof(Vtx) atIndex:0];
			[enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:m->trans * 6 indexType:MTLIndexTypeUInt32 indexBuffer:quadIndex indexBufferOffset:0];
		}
	}
	[enc endEncoding];
	if (!mips) return;
	id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
	[blit generateMipmapsForTexture:tex];
	[blit endEncoding];
}

#define MAX_DRAWS (MAX_SLOTS * 20 + 16)
#define SLOT_TEX 100

typedef struct {
	QuadUniforms u;
	int tex;
} Draw;

typedef struct {
	Draw *items;
	int count, gliding;
	float w, h;
} DrawList;

static float unitClamp(float x) {
	return x < 0.0f ? 0.0f : (x > 1.0f ? 1.0f : x);
}

static QuadUniforms *push(DrawList *l, int tex, int mode, float x0, float y0, float x1, float y1, float ps, float shade, float alpha) {
	static _Thread_local QuadUniforms unused;
	if (alpha <= 0.003f || l->count >= MAX_DRAWS || x1 <= x0 || y1 <= y0) return &unused;
	if (tex < GUI_COUNT && mode != QUAD_SOLID && !guiTex[tex]) return &unused;
	Draw *d = &l->items[l->count++];
	GuiShape g = tex < GUI_COUNT ? guiShape[tex] : (GuiShape){1, 1, 0, 0, 0, 0};
	d->tex = tex;
	d->u.dst = l->gliding ? (simd_float4){x0, y0, x1, y1} : (simd_float4){roundf(x0), roundf(y0), roundf(x1), roundf(y1)};
	d->u.src = (simd_float4){g.w, g.h, ps, mode};
	d->u.border = (simd_float4){g.l, g.t, g.r, g.b};
	d->u.crop = (simd_float4){0, 0, 0, 0};
	d->u.tint = (simd_float4){shade, shade, shade, alpha};
	d->u.view = (simd_float4){l->w, l->h, 1e9f, 0};
	return &d->u;
}

static void pushSprite(DrawList *l, int tex, float cx, float cy, float ps, float shade, float alpha) {
	float w = guiShape[tex].w * ps * 0.5f, h = guiShape[tex].h * ps * 0.5f;
	push(l, tex, QUAD_STRETCH, cx - w, cy - h, cx + w, cy + h, ps, shade, alpha);
}

static void pushCard(DrawList *l, MWSlot *s, int index, float W, float H) {
	float u = G.unit, gs = u;
	float z = unitClamp(s->zoom);
	l->gliding = z > 0.0f;
	float hover = unitClamp(s->hover), press = unitClamp(s->press), lock = unitClamp(s->lock), gen = unitClamp(s->gen), has = unitClamp(s->has);
	float alpha = unitClamp(s->alpha) * unitClamp(s->appear * 1.4f);
	float over = alpha * unitClamp(1.0f - z * 3.5f);
	float rise = fmaxf(0.0f, 1.0f - s->appear) * 7.0f * gs;
	float drop = z > 0.0f ? rise + press * gs : roundf(rise) + (press > 0.4f ? gs : 0.0f);
	float x0 = s->cx - s->hw, y0 = s->cy - s->hh + drop, x1 = s->cx + s->hw, y1 = s->cy + s->hh + drop;
	x0 -= x0 * z;
	y0 -= y0 * z;
	x1 += (W - x1) * z;
	y1 += (H - y1) * z;
	if (has < 0.999f) {
		push(l, GUI_DIRT, QUAD_SOLID, x0, y0, x1, y1, 1, 0.07f, alpha);
		push(l, GUI_DIRT, QUAD_TILE, x0, y0, x1, y1, u * 2.0f, 0.25f + 0.06f * hover, alpha);
	}
	push(l, SLOT_TEX + index, QUAD_IMAGE, x0, y0, x1, y1, 1, 1.0f + 0.07f * hover - 0.12f * press, alpha * has);
	float f = 3.0f * u;
	float idle = 0.62f + 0.38f * fmaxf(has, lock);
	push(l, GUI_FRAME, QUAD_NINE, x0 - f, y0 - f, x1 + f, y1 + f, u, idle + 0.12f * hover, over);
	push(l, GUI_SELECTION, QUAD_NINE, x0 - f - u, y0 - f - u, x1 + f + u, y1 + f, u, 1.0f, over * lock)->crop = (simd_float4){1, 1, 1, 0};
	float e = f + u, ring = over * hover;
	push(l, GUI_FRAME, QUAD_SOLID, x0 - e, y0 - e, x1 + e, y0 - f, 1, 1.0f, ring);
	push(l, GUI_FRAME, QUAD_SOLID, x0 - e, y1 + f, x1 + e, y1 + e, 1, 1.0f, ring);
	push(l, GUI_FRAME, QUAD_SOLID, x0 - e, y0 - f, x0 - f, y1 + f, 1, 1.0f, ring);
	push(l, GUI_FRAME, QUAD_SOLID, x1 + f, y0 - f, x1 + e, y1 + f, 1, 1.0f, ring);
	GuiShape bar = guiShape[GUI_BAR_BACK];
	if (gen > 0.01f && bar.w > 0) {
		float bp = u;
		while (bp > 1.0f && bar.w * bp > (x1 - x0) * 0.86f) bp -= 1.0f;
		float bw = bar.w * bp, bx = roundf((x0 + x1 - bw) * 0.5f), by = y1 - 6.0f * u - bar.h * bp;
		push(l, GUI_BAR_BACK, QUAD_STRETCH, bx, by, bx + bw, by + bar.h * bp, bp, 1.0f, over * gen);
		float filled = floorf(bar.w * unitClamp(s->prog));
		if (filled >= 1.0f) push(l, GUI_BAR_FILL, QUAD_STRETCH, bx, by, bx + bw, by + bar.h * bp, bp, 1.0f, over * gen)->view.z = filled;
	}
	push(l, GUI_JOIN, QUAD_STRETCH, x0 - 6.0f * u, y1 - 31.0f * u, x0 + 26.0f * u, y1 + u, u, 1.0f, over * hover * has);
	if (s->lock > 0.01f) {
		float pop = settled(s->lock, s->lockV, 1.0f) ? 1.0f : fmaxf(0.0f, s->lock);
		float ly = y0 + 14.0f * u;
		pushSprite(l, GUI_LOCK, x1 - 14.0f * u, ly, u * pop, 1.0f, over * unitClamp(lock * 2.0f));
		for (int i = 0; i < s->order && i < 5; i++) pushSprite(l, GUI_EYE, x1 - (34.0f + 13.0f * i) * u, ly, u * pop, 1.0f, over * unitClamp(lock * 2.0f));
	}
}

static PanoramaUniforms panoramaUniforms(float aspect) {
	float t = tanf(42.5f * (float)M_PI / 180.0f);
	float a = -190.0f * (float)M_PI / 180.0f, b = -G.spin * (float)M_PI / 180.0f;
	simd_float3 in[3] = {{aspect * t, 0, 0}, {0, t, 0}, {0, 0, -1}};
	simd_float4 out[3];
	for (int i = 0; i < 3; i++) {
		float y = in[i].y * cosf(a) - in[i].z * sinf(a), z = in[i].y * sinf(a) + in[i].z * cosf(a), x = in[i].x;
		out[i] = (simd_float4){x * cosf(b) + z * sinf(b), y, -x * sinf(b) + z * cosf(b), 0};
	}
	return (PanoramaUniforms){out[0], out[1], out[2]};
}

static int follow(MWSlot *s, float dt) {
	if (!s->live) return 0;
	float x = s->goalX - s->eyeX, y = s->goalY - s->eyeY, z = s->goalZ - s->eyeZ;
	float yaw = remainderf(s->goalYaw - s->yawDeg, 360.0f), pitch = s->goalPitch - s->pitchDeg, fov = s->goalFov - s->fov;
	float far = x * x + y * y + z * z;
	int near = far < 1e-7f && fabsf(yaw) < 0.004f && fabsf(pitch) < 0.004f && fabsf(fov) < 0.01f;
	if (near && x == 0 && y == 0 && z == 0 && yaw == 0 && pitch == 0 && fov == 0) return 0;
	float k = near || far > 64.0f ? 1.0f : 1.0f - expf(-dt / fminf(0.07f, fmaxf(0.003f, s->pace)));
	s->eyeX = k == 1.0f ? s->goalX : s->eyeX + x * k;
	s->eyeY = k == 1.0f ? s->goalY : s->eyeY + y * k;
	s->eyeZ = k == 1.0f ? s->goalZ : s->eyeZ + z * k;
	s->yawDeg = k == 1.0f ? s->goalYaw : s->yawDeg + yaw * k;
	s->pitchDeg = k == 1.0f ? s->goalPitch : s->pitchDeg + pitch * k;
	s->fov = k == 1.0f ? s->goalFov : s->fov + fov * k;
	s->needsRender = 1;
	return 1;
}

static int renderFrame(id<MTLCommandBuffer> cb, id<MTLTexture> target, double now, float dt) {
	id<MTLTexture> texs[MAX_SLOTS];
	id<MTLTexture> skins[GUI_COUNT];
	NSArray<MWMesh *> *meshLists[MAX_SLOTS];
	int render[MAX_SLOTS];
	PreviewUniforms pus[MAX_SLOTS];
	Draw items[MAX_DRAWS];
	int animating = 0;
	pthread_mutex_lock(&G.mu);
	int W = (int)target.width, H = (int)target.height;
	DrawList list = {items, 0, 0, W, H};
	int n = G.count;
	layoutSlots(W, H);
	int tw = 0, th = 0;
	if (n > 0) {
		tw = (int)fminf(1400.0f, slots[0]->hw * 2.0f);
		th = (int)(tw * slots[0]->hh / slots[0]->hw);
		if (tw < 16) tw = 16;
		if (th < 16) th = 16;
	}
	int sel = G.selected;
	for (int i = 0; i < n; i++) {
		MWSlot *s = slots[i];
		int generating = s->state == 1;
		float tHover = (G.hovered == i && sel < 0 && s->state >= 1) ? 1.0f : 0.0f;
		float tPress = (G.pressed == i) ? 1.0f : 0.0f;
		float tLock = s->state == 3 ? 1.0f : 0.0f;
		float tGen = generating ? 1.0f : 0.0f;
		float tZoom = sel == i ? 1.0f : 0.0f;
		float tAlpha = (sel >= 0 && sel != i) ? 0.0f : 1.0f;
		float tAppear = (now >= s->appearAt && s->state != 0) ? 1.0f : 0.0f;
		float tHas = (s->hasGrid && s->chunks > 0) ? 1.0f : 0.0f;
		spring(&s->hover, &s->hoverV, tHover, 700, 50, dt);
		spring(&s->press, &s->pressV, tPress, 900, 44, dt);
		spring(&s->lock, &s->lockV, tLock, 300, 22, dt);
		spring(&s->gen, &s->genV, tGen, 200, 28, dt);
		spring(&s->zoom, &s->zoomV, tZoom * 1.025f, 190, 27.6f, dt);
		if (tZoom == 1.0f && s->zoom >= 1.0f) {
			s->zoom = 1;
			s->zoomV = 0;
		}
		spring(&s->alpha, &s->alphaV, tAlpha, 380, 40, dt);
		spring(&s->appear, &s->appearV, tAppear, 260, 26, dt);
		spring(&s->has, &s->hasV, tHas, 160, 26, dt);
		spring(&s->yaw, &s->yawV, tHover * 0.05f, sel == i ? 190 : 28, sel == i ? 27.6f : 9, dt);
		if (sel == i && settled(s->yaw, s->yawV, 0)) s->yaw = s->yawV = 0;
		int following = sel == i && follow(s, dt);
		s->prog += (s->progress - s->prog) * fminf(1.0f, dt * 10.0f);
		int moving = !settled(s->hover, s->hoverV, tHover) || !settled(s->press, s->pressV, tPress) || !settled(s->lock, s->lockV, tLock) || !settled(s->gen, s->genV, tGen)
			|| !settled(s->zoom, s->zoomV, tZoom) || !settled(s->alpha, s->alphaV, tAlpha) || !settled(s->appear, s->appearV, tAppear) || !settled(s->has, s->hasV, tHas)
			|| fabsf(s->prog - s->progress) > 0.002f || (now < s->appearAt && s->state != 0);
		int turning = !settled(s->yaw, s->yawV, tHover * 0.05f);
		if (moving || turning || following) animating = 1;
		int large = sel == i || (sel < 0 && G.warm == i);
		int sw = large ? W : tw, sh = large ? H : th;
		if (s->texW != sw || s->texH != sh || !s->tex) {
			MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:sw height:sh mipmapped:YES];
			td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
			td.storageMode = MTLStorageModePrivate;
			s->tex = [device newTextureWithDescriptor:td];
			s->texW = sw;
			s->texH = sh;
			s->needsRender = 1;
		}
		if (turning) s->needsRender = 1;
		render[i] = s->needsRender && s->hasGrid && (sel < 0 || sel == i);
		if (render[i]) {
			pus[i] = previewUniforms(s);
			meshLists[i] = [s->meshes copy];
		}
		if (sel < 0 || sel == i) s->needsRender = 0;
		texs[i] = s->tex;
	}
	float gs = G.margin / 12.0f;
	MWSlot *stage = sel >= 0 && sel < n ? slots[sel] : nil;
	int filled = stage && stage->zoom >= 1.0f && stage->has > 0.997f && stage->alpha > 0.997f && stage->appear > 0.997f;
	if (filled) push(&list, SLOT_TEX + sel, QUAD_IMAGE, 0, 0, W, H, 1, 1.0f, 1.0f);
	else {
		push(&list, GUI_MENU, QUAD_TILE, 0, 0, W, H, gs * 2.0f, 1.0f, 1.0f);
		push(&list, GUI_LIST, QUAD_TILE, 0, 0, W, H, gs * 2.0f, 1.0f, 1.0f);
	}
	for (int pass = 0; pass < 2 && !filled; pass++) {
		for (int i = 0; i < n; i++) {
			if ((i == sel) == (pass == 1)) pushCard(&list, slots[i], i, W, H);
		}
	}
	for (int i = 0; i < GUI_COUNT; i++) skins[i] = guiTex[i];
	id<MTLTexture> atlas = atlasTex, pano = filled ? nil : panoramaTex;
	PanoramaUniforms pu = panoramaUniforms((float)W / (float)H);
	pthread_mutex_unlock(&G.mu);
	for (int i = 0; i < n; i++) {
		if (render[i]) renderPreview(cb, texs[i], pus[i], meshLists[i], atlas, !filled);
	}
	MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor new];
	rp.colorAttachments[0].texture = target;
	rp.colorAttachments[0].loadAction = MTLLoadActionClear;
	rp.colorAttachments[0].clearColor = MTLClearColorMake(0.09, 0.09, 0.09, 1);
	rp.colorAttachments[0].storeAction = MTLStoreActionStore;
	id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:rp];
	if (pano) {
		[enc setRenderPipelineState:panoramaPipe];
		[enc setFragmentBytes:&pu length:sizeof(pu) atIndex:0];
		[enc setFragmentTexture:pano atIndex:0];
		[enc setFragmentSamplerState:softSampler atIndex:0];
		[enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
	}
	[enc setRenderPipelineState:quadPipe];
	[enc setFragmentSamplerState:pixelSampler atIndex:0];
	[enc setFragmentSamplerState:softSampler atIndex:1];
	for (int i = 0; i < list.count; i++) {
		int t = items[i].tex;
		[enc setVertexBytes:&items[i].u length:sizeof(QuadUniforms) atIndex:0];
		[enc setFragmentBytes:&items[i].u length:sizeof(QuadUniforms) atIndex:0];
		[enc setFragmentTexture:(t >= SLOT_TEX ? texs[t - SLOT_TEX] : skins[t]) ?: blankTex atIndex:0];
		[enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:6];
	}
	[enc endEncoding];
	return animating;
}

static _Atomic long presented;

#define REC_SLOTS 3
static id<MTLTexture> recTex[REC_SLOTS];
static _Atomic int recUse[REC_SLOTS];
static _Atomic int recLatest = -1;
static _Atomic int recWanted, fading;
static _Atomic double recAsked, fadeStart;

static void recordCopy(id<MTLCommandBuffer> cb, id<MTLTexture> src) {
	int latest = atomic_load(&recLatest), pick = -1;
	for (int i = 0; i < REC_SLOTS && pick < 0; i++)
		if (i != latest && atomic_load(&recUse[i]) == 0) pick = i;
	if (pick < 0) return;
	id<MTLTexture> t = recTex[pick];
	if (!t || t.width != src.width || t.height != src.height || t.pixelFormat != src.pixelFormat) {
		MTLTextureDescriptor *d = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:src.pixelFormat width:src.width height:src.height mipmapped:NO];
		d.usage = MTLTextureUsageShaderRead;
		d.storageMode = MTLStorageModePrivate;
		t = [device newTextureWithDescriptor:d];
		if (!t) return;
		recTex[pick] = t;
	}
	atomic_fetch_add(&recUse[pick], 1);
	id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
	[blit copyFromTexture:src toTexture:t];
	[blit endEncoding];
	[cb addCompletedHandler:^(id<MTLCommandBuffer> done) {
		if (done.status == MTLCommandBufferStatusCompleted) atomic_store(&recLatest, pick);
		atomic_fetch_sub(&recUse[pick], 1);
	}];
}

static void *renderLoop(void *arg) {
	pthread_setname_np("multi-wall");
	pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
	while (1) {
		pthread_mutex_lock(&G.mu);
		while (G.running && (!G.visible || !G.dirty)) pthread_cond_wait(&G.cv, &G.mu);
		if (!G.running) {
			pthread_mutex_unlock(&G.mu);
			break;
		}
		G.dirty = 0;
		int w = G.pxW, h = G.pxH;
		pthread_mutex_unlock(&G.mu);
		@autoreleasepool {
			if (w < 8 || h < 8) {
				usleep(8000);
				continue;
			}
			CGSize size = layer.drawableSize;
			if ((int)size.width != w || (int)size.height != h) layer.drawableSize = CGSizeMake(w, h);
			int sharing = atomic_load(&recWanted) && CACurrentMediaTime() - atomic_load(&recAsked) < 1.0;
			if (!sharing) atomic_store(&recWanted, 0);
			if (layer.framebufferOnly == sharing) layer.framebufferOnly = !sharing;
			id<CAMetalDrawable> drawable = [layer nextDrawable];
			if (!drawable) {
				usleep(8000);
				pthread_mutex_lock(&G.mu);
				G.dirty = 1;
				pthread_mutex_unlock(&G.mu);
				continue;
			}
			double now = CACurrentMediaTime();
			float dt = (float)(now - G.last);
			if (dt > 0.05f || dt < 0) dt = 0.008f;
			G.last = now;
			id<MTLCommandBuffer> cb = [queue commandBuffer];
			int animating = renderFrame(cb, drawable.texture, now, dt);
			if (sharing) {
				if (drawable.texture.framebufferOnly) animating = 1;
				else recordCopy(cb, drawable.texture);
			}
			[cb presentDrawable:drawable];
			[cb commit];
			presented++;
			if (animating) {
				pthread_mutex_lock(&G.mu);
				G.dirty = 1;
				pthread_mutex_unlock(&G.mu);
			}
		}
	}
	return NULL;
}

static void onMain(void (^block)(void)) {
	if ([NSThread isMainThread]) block();
	else dispatch_async(dispatch_get_main_queue(), block);
}

static NSWindow *hostWindow;

static void attachView(void) {
	if (!view || !hostWindow) return;
	NSView *content = hostWindow.contentView;
	if (!content) return;
	NSView *host = content.superview;
	if (host) {
		if (view.superview != host || [host.subviews indexOfObject:view] < [host.subviews indexOfObject:content]) {
			[view removeFromSuperview];
			[host addSubview:view positioned:NSWindowAbove relativeTo:content];
		}
		if (!NSEqualRects(view.frame, content.frame)) view.frame = content.frame;
	} else {
		if (view.superview != content) {
			[view removeFromSuperview];
			[content addSubview:view];
		}
		if (!NSEqualRects(view.frame, content.bounds)) view.frame = content.bounds;
	}
	layer.contentsScale = hostWindow.backingScaleFactor;
}

MW_EXPORT void mw_attach(void *nsWindow) {
	if (!G.inited || G.headless || !nsWindow) return;
	onMain(^{
		hostWindow = (__bridge NSWindow *)nsWindow;
		attachView();
	});
}

MW_EXPORT int mw_init(void *nsWindow) {
	if (G.inited) return 1;
	@autoreleasepool {
		if (!setupMetal()) return 0;
		for (int i = 0; i < MAX_SLOTS; i++) slots[i] = [MWSlot new];
		G.selected = -1;
		G.hovered = -1;
		G.pressed = -1;
		G.warm = -1;
		G.scale = 2.0f;
		G.volume = 0.8f;
		G.fov = 70.0f;
		G.winding = getenv("MULTI_WINDING") ? 1 : 0;
		G.epoch = CACurrentMediaTime();
		G.headless = nsWindow == NULL;
		if (nsWindow) {
			onMain(^{
				NSWindow *window = (__bridge NSWindow *)nsWindow;
				hostWindow = window;
				NSView *content = window.contentView;
				if (!content) return;
				NSView *host = content.superview;
				view = [[MWView alloc] initWithFrame:host ? content.frame : content.bounds];
				view.wantsLayer = YES;
				view.layerContentsRedrawPolicy = NSViewLayerContentsRedrawNever;
				view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
				view.hidden = YES;
				layer = (CAMetalLayer *)view.layer;
				layer.device = device;
				layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
				layer.framebufferOnly = YES;
				layer.opaque = YES;
				layer.displaySyncEnabled = YES;
				layer.maximumDrawableCount = 3;
				layer.allowsNextDrawableTimeout = YES;
				layer.contentsScale = window.backingScaleFactor;
				layer.colorspace = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
				if (host) [host addSubview:view positioned:NSWindowAbove relativeTo:content];
				else [content addSubview:view];
				setupAudio();
				G.running = 1;
				pthread_create(&G.thread, NULL, renderLoop, NULL);
			});
		}
		G.inited = 1;
	}
	return 1;
}

static void fadeView(float from, float to, double seconds, void (^done)(void)) {
	CABasicAnimation *fade = [CABasicAnimation animationWithKeyPath:@"opacity"];
	fade.fromValue = @(from);
	fade.toValue = @(to);
	fade.duration = seconds;
	fade.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
	float rate = hostWindow.screen.maximumFramesPerSecond;
	if (rate >= 60) fade.preferredFrameRateRange = CAFrameRateRangeMake(60, rate, rate);
	[CATransaction begin];
	[CATransaction setDisableActions:YES];
	if (done) [CATransaction setCompletionBlock:done];
	view.alphaValue = to;
	[view.layer addAnimation:fade forKey:@"fade"];
	[CATransaction commit];
	[CATransaction flush];
}

static void bringUp(long seen, double seconds) {
	float from = view.hidden ? 0.0f : view.layer.presentationLayer.opacity;
	attachView();
	[CATransaction begin];
	[CATransaction setDisableActions:YES];
	[view.layer removeAllAnimations];
	view.alphaValue = from;
	view.hidden = NO;
	[CATransaction commit];
	[CATransaction flush];
	for (int i = 0; i < 40 && atomic_load(&presented) <= seen; i++) usleep(1000);
	fadeView(from, 1.0f, seconds, nil);
	startAudio();
}

MW_EXPORT void mw_resize(int w, int h, float scale) {
	pthread_mutex_lock(&G.mu);
	if (G.pxW != w || G.pxH != h || G.scale != scale) {
		G.pxW = w;
		G.pxH = h;
		G.scale = scale;
		for (int i = 0; i < MAX_SLOTS; i++) slots[i]->needsRender = 1;
		wake();
		if (!G.headless) dispatch_async(dispatch_get_main_queue(), ^{ attachView(); });
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_show(int count) {
	if (!G.inited) return;
	if (count > MAX_SLOTS) count = MAX_SLOTS;
	double now = CACurrentMediaTime();
	pthread_mutex_lock(&G.mu);
	int was = G.visible;
	long seen = atomic_load(&presented);
	G.count = count;
	G.selected = -1;
	G.hovered = -1;
	G.pressed = -1;
	G.warm = -1;
	G.visible = 1;
	G.showGeneration++;
	atomic_store(&fading, 0);
	if (!was) atomic_store(&recLatest, -1);
	G.last = now;
	for (int i = 0; i < MAX_SLOTS; i++) {
		MWSlot *s = slots[i];
		s->zoom = s->zoomV = 0;
		s->alpha = 1;
		s->alphaV = 0;
		s->live = 0;
		s->hover = s->hoverV = s->press = s->pressV = 0;
		if (!was) {
			s->appear = s->appearV = 0;
			s->appearAt = now + 0.04 + i * 0.028;
		}
		s->needsRender = 1;
	}
	wake();
	pthread_mutex_unlock(&G.mu);
	if (G.headless) return;
	onMain(^{
		if (!was) {
			bringUp(seen, 0.08);
			return;
		}
		startAudio();
		attachView();
		[view.layer removeAllAnimations];
		view.hidden = NO;
		view.alphaValue = 1.0;
	});
}

MW_EXPORT void mw_hide(int animated) {
	if (!G.inited) return;
	pthread_mutex_lock(&G.mu);
	int was = G.visible;
	int generation = G.showGeneration;
	pthread_mutex_unlock(&G.mu);
	if (!was) return;
	void (^finish)(void) = ^{
		pthread_mutex_lock(&G.mu);
		int current = G.showGeneration == generation;
		if (current) {
			G.visible = 0;
			atomic_store(&fading, 0);
		}
		pthread_mutex_unlock(&G.mu);
		if (!current) return;
		view.hidden = YES;
		view.alphaValue = 1.0;
	};
	if (G.headless) {
		pthread_mutex_lock(&G.mu);
		G.visible = 0;
		pthread_mutex_unlock(&G.mu);
		return;
	}
	onMain(^{
		stopAudioLater();
		if (!animated) {
			finish();
			return;
		}
		atomic_store(&fadeStart, CACurrentMediaTime());
		atomic_store(&fading, 1);
		fadeView(view.layer.presentationLayer ? view.layer.presentationLayer.opacity : 1.0f, 0.0f, FADE_OUT, finish);
	});
}

MW_EXPORT void mw_debug(char *out, int size) {
	if (!G.inited || G.headless) {
		snprintf(out, size, "uninitialised");
		return;
	}
	__block NSString *text = nil;
	void (^read)(void) = ^{
		NSView *host = view.superview;
		NSUInteger index = host ? [host.subviews indexOfObject:view] : NSNotFound;
		text = [NSString stringWithFormat:@"visible=%d hidden=%d alpha=%.2f window=%d host=%d order=%lu/%lu frame=%.0fx%.0f hostframe=%.0fx%.0f drawable=%.0fx%.0f presented=%ld opacity=%.2f layerhidden=%d",
			G.visible, view.hidden, view.alphaValue, view.window != nil, host != nil, (unsigned long)index, (unsigned long)host.subviews.count,
			view.frame.size.width, view.frame.size.height, host.frame.size.width, host.frame.size.height, layer.drawableSize.width, layer.drawableSize.height,
			(long)presented, view.layer.opacity, view.layer.hidden];
	};
	if ([NSThread isMainThread]) read();
	else dispatch_sync(dispatch_get_main_queue(), read);
	snprintf(out, size, "%s", text.UTF8String);
}

MW_EXPORT int mw_window_shot(const char *path) {
	if (!G.inited || G.headless) return 0;
	typedef CGImageRef (*Grab)(CGRect, uint32_t, uint32_t, uint32_t);
	Grab grab = (Grab)dlsym(RTLD_DEFAULT, "CGWindowListCreateImage");
	if (!grab) return -1;
	__block uint32_t number = 0;
	void (^read)(void) = ^{ number = (uint32_t)hostWindow.windowNumber; };
	if ([NSThread isMainThread]) read();
	else dispatch_sync(dispatch_get_main_queue(), read);
	CGImageRef image = grab(CGRectNull, 1u << 3, number, 1u << 0);
	if (!image) return -2;
	NSURL *url = [NSURL fileURLWithPath:[NSString stringWithUTF8String:path]];
	CGImageDestinationRef dest = CGImageDestinationCreateWithURL((__bridge CFURLRef)url, CFSTR("public.png"), 1, NULL);
	int ok = 0;
	if (dest) {
		CGImageDestinationAddImage(dest, image, NULL);
		ok = CGImageDestinationFinalize(dest) ? (int)CGImageGetWidth(image) : -3;
		CFRelease(dest);
	}
	CGImageRelease(image);
	return ok;
}

MW_EXPORT void *mw_record_frame(int *slot, float *alpha) {
	*slot = -1;
	*alpha = 0;
	if (!G.inited || G.headless) return NULL;
	atomic_store(&recAsked, CACurrentMediaTime());
	if (!atomic_exchange(&recWanted, 1)) {
		pthread_mutex_lock(&G.mu);
		wake();
		pthread_mutex_unlock(&G.mu);
	}
	if (!G.visible) return NULL;
	int i = atomic_load(&recLatest);
	if (i < 0) return NULL;
	atomic_fetch_add(&recUse[i], 1);
	if (atomic_load(&recLatest) != i || !recTex[i]) {
		atomic_fetch_sub(&recUse[i], 1);
		return NULL;
	}
	float a = 1;
	int mode = atomic_load(&fading);
	if (mode) {
		double x = (CACurrentMediaTime() - atomic_load(&fadeStart)) / (mode == 1 ? FADE_OUT : FADE_IN);
		x = x < 0 ? 0 : x > 1 ? 1 : x;
		x = x * x * (3 - 2 * x);
		a = (float) (mode == 1 ? 1 - x : x);
	}
	*slot = i;
	*alpha = a;
	return (__bridge_retained void *) recTex[i];
}

MW_EXPORT void mw_record_done(int slot) {
	if (slot >= 0 && slot < REC_SLOTS) atomic_fetch_sub(&recUse[slot], 1);
}

MW_EXPORT int mw_visible(void) {
	return G.visible;
}

MW_EXPORT void mw_atlas(const uint32_t *pixels, int w, int h, int level, int levels) {
	static id<MTLTexture> pending;
	if (!G.inited || w <= 0 || h <= 0) return;
	if (level == 0) {
		int fit = 1;
		while (fit < levels && (w >> fit) > 0 && (h >> fit) > 0) fit++;
		MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
		td.mipmapLevelCount = fit;
		pending = [device newTextureWithDescriptor:td];
	}
	if (!pending || level >= (int)pending.mipmapLevelCount) return;
	[pending replaceRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:level withBytes:pixels bytesPerRow:w * 4];
	if (level != (int)pending.mipmapLevelCount - 1) return;
	pthread_mutex_lock(&G.mu);
	atlasTex = pending;
	pending = nil;
	for (int i = 0; i < MAX_SLOTS; i++) slots[i]->needsRender = 1;
	wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_gui(int kind, const uint32_t *pixels, int w, int h, const int32_t *shape) {
	if (!G.inited || kind < 0 || kind >= GUI_COUNT || w <= 0 || h <= 0) return;
	MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
	id<MTLTexture> tex = [device newTextureWithDescriptor:td];
	[tex replaceRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0 withBytes:pixels bytesPerRow:w * 4];
	pthread_mutex_lock(&G.mu);
	guiTex[kind] = tex;
	guiShape[kind] = (GuiShape){shape[0], shape[1], shape[2], shape[3], shape[4], shape[5]};
	wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_panorama(int face, const uint32_t *pixels, int size, float blur) {
	static id<MTLTexture> pending;
	if (!G.inited || face < 0 || face > 5 || size <= 0) return;
	@autoreleasepool {
		if (face == 0) {
			MTLTextureDescriptor *td = [MTLTextureDescriptor textureCubeDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm size:size mipmapped:blur >= 1.0f];
			pending = [device newTextureWithDescriptor:td];
		}
		if (!pending || (int)pending.width != size) return;
		uint32_t *flipped = malloc((size_t)size * size * 4);
		for (int y = 0; y < size; y++) memcpy(flipped + (size_t)y * size, pixels + (size_t)(size - 1 - y) * size, (size_t)size * 4);
		[pending replaceRegion:MTLRegionMake2D(0, 0, size, size) mipmapLevel:0 slice:face withBytes:flipped bytesPerRow:size * 4 bytesPerImage:0];
		free(flipped);
		if (face != 5) return;
		id<MTLTexture> done = pending;
		pending = nil;
		if (blur >= 1.0f) {
			int out = size < 512 ? size : 512;
			MTLTextureDescriptor *td = [MTLTextureDescriptor textureCubeDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm size:out mipmapped:NO];
			td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
			td.storageMode = MTLStorageModePrivate;
			id<MTLTexture> soft = [device newTextureWithDescriptor:td];
			id<MTLCommandBuffer> cb = [queue commandBuffer];
			id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
			[blit generateMipmapsForTexture:done];
			[blit endEncoding];
			float sigma = sqrtf(blur * (blur + 1.0f)) * 1.8326f / 1080.0f * 1.5f;
			float texels = sigma * size * 0.5f;
			for (int f = 0; f < 6; f++) {
				MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor new];
				rp.colorAttachments[0].texture = soft;
				rp.colorAttachments[0].slice = f;
				rp.colorAttachments[0].loadAction = MTLLoadActionDontCare;
				rp.colorAttachments[0].storeAction = MTLStoreActionStore;
				id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:rp];
				simd_float4 k = {f, sigma, fmaxf(0.0f, log2f(texels * 0.35f)), 0};
				[enc setRenderPipelineState:blurPipe];
				[enc setFragmentBytes:&k length:sizeof(k) atIndex:0];
				[enc setFragmentTexture:done atIndex:0];
				[enc setFragmentSamplerState:softSampler atIndex:0];
				[enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
				[enc endEncoding];
			}
			[cb commit];
			[cb waitUntilCompleted];
			if (cb.status == MTLCommandBufferStatusCompleted) done = soft;
		}
		pthread_mutex_lock(&G.mu);
		panoramaTex = done;
		wake();
		pthread_mutex_unlock(&G.mu);
	}
}

MW_EXPORT void mw_look(float gui, float spin) {
	pthread_mutex_lock(&G.mu);
	int resized = G.gui != gui;
	int turned = G.spin != spin;
	G.gui = gui;
	G.spin = spin;
	if (resized) for (int i = 0; i < MAX_SLOTS; i++) slots[i]->needsRender = 1;
	if (G.visible && (resized || (turned && CACurrentMediaTime() - G.last > 0.0125))) wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_clouds(const uint32_t *pixels, int w, int h) {
	if (!G.inited || w <= 0 || h <= 0) return;
	MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
	id<MTLTexture> tex = [device newTextureWithDescriptor:td];
	[tex replaceRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0 withBytes:pixels bytesPerRow:w * 4];
	pthread_mutex_lock(&G.mu);
	cloudTex = tex;
	for (int i = 0; i < MAX_SLOTS; i++) slots[i]->needsRender = 1;
	wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_slot_env(int slot, const float *env) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	pthread_mutex_lock(&G.mu);
	memcpy(slots[slot]->env, env, sizeof(float) * 20);
	slots[slot]->needsRender = 1;
	wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_slot_begin(int slot, float ex, float ey, float ez, float yaw, float pitch, float fogEnd) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	pthread_mutex_lock(&G.mu);
	MWSlot *s = slots[slot];
	s->eyeX = ex;
	s->eyeY = ey;
	s->eyeZ = ez;
	s->yawDeg = yaw;
	s->pitchDeg = pitch;
	s->fogEnd = fogEnd;
	const float env[20] = {0.47f, 0.65f, 1.0f, 0.75f, 0.85f, 1.0f, 0, 0, 192.33f, 1, 1, 1, 0, 0, 1024, fogEnd - 12, fogEnd, fogEnd, 2048, 0};
	memcpy(s->env, env, sizeof(env));
	s->meshes = [NSMutableArray new];
	s->chunks = 0;
	s->hasGrid = 1;
	s->needsRender = 1;
	s->has = s->hasV = 0;
	s->live = 0;
	wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_slot_mesh(int slot, const int32_t *data, int opaque, int trans, float ox, float oz) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	if (opaque > MAX_QUADS) opaque = MAX_QUADS;
	if (trans > MAX_QUADS) trans = MAX_QUADS;
	MWMesh *m = [MWMesh new];
	m->opaque = opaque;
	m->trans = trans;
	m->off = (simd_float4){ox, 0, oz, 0};
	const Vtx *vtx = (const Vtx *)data;
	simd_float3 low = {1e9f, 1e9f, 1e9f}, high = -low;
	for (int i = 0; i < (opaque + trans) * 4; i++) {
		simd_float3 p = {vtx[i].x, vtx[i].y, vtx[i].z};
		low = simd_min(low, p);
		high = simd_max(high, p);
	}
	m->low = low / 128.0f + m->off.xyz;
	m->high = high / 128.0f + m->off.xyz;
	if (opaque + trans > 0) m->buffer = [device newBufferWithBytes:data length:(NSUInteger)(opaque + trans) * 4 * sizeof(Vtx) options:MTLResourceStorageModeShared];
	pthread_mutex_lock(&G.mu);
	MWSlot *s = slots[slot];
	if (s->hasGrid) {
		if (m->buffer) [s->meshes addObject:m];
		s->chunks++;
		s->needsRender = 1;
		if (G.visible) wake();
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_slot_state(int slot, int state, float progress, int order) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	double now = CACurrentMediaTime();
	pthread_mutex_lock(&G.mu);
	MWSlot *s = slots[slot];
	if (s->state != state || fabsf(s->progress - progress) > 0.001f || s->order != order) {
		if (s->state == 0 && state != 0) {
			s->appear = s->appearV = 0;
			if (s->appearAt < now) s->appearAt = now;
			s->prog = 0;
		}
		s->state = state;
		s->progress = progress;
		s->order = order;
		if (G.visible) wake();
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_slot_clear(int slot, float delay) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	double now = CACurrentMediaTime();
	pthread_mutex_lock(&G.mu);
	MWSlot *s = slots[slot];
	s->hasGrid = 0;
	s->meshes = nil;
	s->chunks = 0;
	s->state = 0;
	s->progress = 0;
	s->prog = 0;
	s->order = 0;
	s->has = s->hasV = 0;
	s->appear = 0;
	s->appearV = 0;
	s->appearAt = now + delay;
	if (G.visible) wake();
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT int mw_pointer(float x, float y) {
	if (!G.inited) return -1;
	pthread_mutex_lock(&G.mu);
	float px = x * G.pxW, py = y * G.pxH;
	int hit = -1;
	for (int i = 0; i < G.count; i++) {
		MWSlot *s = slots[i];
		if (s->state == 0) continue;
		if (fabsf(px - s->cx) <= s->hw && fabsf(py - s->cy) <= s->hh) {
			hit = i;
			break;
		}
	}
	if (hit != G.hovered) {
		G.hovered = hit;
		wake();
	}
	pthread_mutex_unlock(&G.mu);
	return hit;
}

MW_EXPORT void mw_press(int slot) {
	if (!G.inited) return;
	pthread_mutex_lock(&G.mu);
	if (G.pressed != slot) {
		G.pressed = slot;
		if (slot >= 0) G.warm = slot;
		wake();
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_select(int slot) {
	if (!G.inited || slot >= MAX_SLOTS) return;
	double now = CACurrentMediaTime();
	pthread_mutex_lock(&G.mu);
	int direct = slot >= 0 && (!G.visible || atomic_load(&fading) == 1 || G.selected >= 0);
	long seen = atomic_load(&presented);
	G.selected = slot;
	G.pressed = -1;
	if (direct) {
		if (G.count <= slot) G.count = slot + 1;
		if (!G.visible) atomic_store(&recLatest, -1);
		G.visible = 1;
		G.showGeneration++;
		G.last = now;
		MWSlot *s = slots[slot];
		s->zoom = s->alpha = s->appear = s->has = 1;
		s->zoomV = s->alphaV = s->appearV = s->hasV = 0;
		s->hover = s->hoverV = s->press = s->pressV = s->yaw = s->yawV = 0;
		s->appearAt = 0;
		s->needsRender = 1;
		atomic_store(&fadeStart, now);
		atomic_store(&fading, 2);
	}
	wake();
	pthread_mutex_unlock(&G.mu);
	if (direct && !G.headless) onMain(^{ bringUp(seen, FADE_IN); });
}

MW_EXPORT void mw_camera(int slot, float x, float y, float z, float yaw, float pitch, float fov) {
	if (!G.inited || slot < 0 || slot >= MAX_SLOTS) return;
	double now = CACurrentMediaTime();
	pthread_mutex_lock(&G.mu);
	MWSlot *s = slots[slot];
	if (G.visible && G.selected == slot) {
		float gap = (float)(now - s->fedAt);
		if (!s->live) {
			s->live = 1;
			s->fov = G.fov;
			s->pace = 0.05f;
		} else s->pace += ((gap > 0.07f ? 0.07f : gap) - s->pace) * (gap > s->pace ? 0.5f : 0.08f);
		s->fedAt = now;
		s->goalX = x;
		s->goalY = y;
		s->goalZ = z;
		s->goalYaw = yaw;
		s->goalPitch = pitch;
		s->goalFov = fov;
		if (x != s->eyeX || y != s->eyeY || z != s->eyeZ || yaw != s->yawDeg || pitch != s->pitchDeg || fov != s->fov) wake();
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_fov(float fov) {
	pthread_mutex_lock(&G.mu);
	if (fov >= 20.0f && fov <= 140.0f && fov != G.fov) {
		G.fov = fov;
		for (int i = 0; i < MAX_SLOTS; i++) slots[i]->needsRender = 1;
		wake();
	}
	pthread_mutex_unlock(&G.mu);
}

MW_EXPORT void mw_volume(float volume) {
	G.volume = volume;
}

MW_EXPORT void mw_sound(int kind, float semitones, float delay) {
	if (!G.inited || G.headless || !engine || kind < 0 || kind >= SOUND_KINDS || G.volume <= 0.0f) return;
	float volume = G.volume;
	dispatch_block_t play = ^{
		if (!engine.isRunning) startAudio();
		if (!engine.isRunning) return;
		int i = nextPlayer;
		nextPlayer = (nextPlayer + 1) % PLAYERS;
		speeds[i].rate = powf(2.0f, semitones / 12.0f);
		players[i].volume = volume;
		[players[i] scheduleBuffer:sounds[kind] atTime:nil options:AVAudioPlayerNodeBufferInterrupts completionHandler:nil];
		if (!players[i].isPlaying) [players[i] play];
	};
	if (delay <= 0.0f && [NSThread isMainThread]) play();
	else dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), play);
}

MW_EXPORT int mw_snapshot(const char *path, int w, int h, float scale, int frames, float dt) {
	if (!G.inited) return 0;
	@autoreleasepool {
		MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
		td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
		td.storageMode = MTLStorageModeShared;
		id<MTLTexture> target = [device newTextureWithDescriptor:td];
		pthread_mutex_lock(&G.mu);
		G.pxW = w;
		G.pxH = h;
		G.scale = scale;
		pthread_mutex_unlock(&G.mu);
		double now = CACurrentMediaTime();
		for (int i = 0; i < frames; i++) {
			id<MTLCommandBuffer> cb = [queue commandBuffer];
			renderFrame(cb, target, now + 20.0 + i * dt, dt);
			[cb commit];
			[cb waitUntilCompleted];
		}
		uint8_t *pixels = malloc((size_t)w * h * 4);
		[target getBytes:pixels bytesPerRow:w * 4 fromRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0];
		CGColorSpaceRef cs = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
		CGContextRef ctx = CGBitmapContextCreate(pixels, w, h, 8, w * 4, cs, kCGImageAlphaNoneSkipFirst | kCGBitmapByteOrder32Little);
		CGImageRef img = CGBitmapContextCreateImage(ctx);
		NSURL *url = [NSURL fileURLWithPath:[NSString stringWithUTF8String:path]];
		CGImageDestinationRef dest = CGImageDestinationCreateWithURL((__bridge CFURLRef)url, CFSTR("public.png"), 1, NULL);
		int ok = 0;
		if (dest) {
			CGImageDestinationAddImage(dest, img, NULL);
			ok = CGImageDestinationFinalize(dest);
			CFRelease(dest);
		}
		CGImageRelease(img);
		CGContextRelease(ctx);
		CGColorSpaceRelease(cs);
		free(pixels);
		return ok;
	}
}
