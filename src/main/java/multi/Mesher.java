package multi;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3fc;

public final class Mesher implements BlockAndTintGetter {
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
	private final int[] floors = new int[256];
	private final LevelChunk[] around = new LevelChunk[9];
	private final Map<ColorResolver, Long2IntOpenHashMap> tints = new IdentityHashMap<>();
	private final float[] lightmap = new float[16 * 16 * 3];
	private final ModelBlockRenderer blocks;
	private final FluidRenderer fluids;
	private final boolean cutoutLeaves;
	private final int blend;
	private final BlockQuadOutput natural = (x, y, z, quad, instance) -> this.quad(layer(quad.materialInfo().layer()), x, y, z, quad, instance.getColor(), instance, 0, 0);
	private final BlockQuadOutput solid = (x, y, z, quad, instance) -> this.quad(0, x, y, z, quad, instance.getColor(), instance, 0, 0);
	private final FluidRenderer.Output liquid = (layer, x, y, z, quad, color, brightness, light) -> this.quad(
		layer(layer), x, y - (this.pos.getY() & 15) + this.pos.getY() - this.originY, z, quad, color, null, brightness, light
	);
	public int[] opaque = new int[1 << 16];
	public int[] trans = new int[1 << 12];
	public int opaqueQuads;
	public int transQuads;
	private ServerLevel level;
	private int centerX, centerZ, originY;
	private float eyeX, eyeY, eyeZ;
	private long[] order = new long[256];
	private int[] scratch = new int[1 << 12];

	public void eye(float x, float y, float z) {
		this.eyeX = x;
		this.eyeY = y;
		this.eyeZ = z;
	}

	public Mesher() {
		Minecraft mc = Minecraft.getInstance();
		this.blocks = new ModelBlockRenderer(mc.options.ambientOcclusion().get(), true, mc.getBlockColors());
		this.fluids = new FluidRenderer(mc.getModelManager().getFluidStateModelSet());
		this.cutoutLeaves = mc.options.cutoutLeaves().get();
		this.blend = mc.options.biomeBlendRadius().get();
		Arrays.fill(this.lightmap, 1f);
	}

	public void light(float skyFactor, float blockFactor, Vector3fc blockTint, Vector3fc skyColor, Vector3fc ambient, float gamma) {
		float[] tint = {blockTint.x(), blockTint.y(), blockTint.z()}, sky = {skyColor.x(), skyColor.y(), skyColor.z()}, base = {ambient.x(), ambient.y(), ambient.z()};
		float[] color = new float[3];
		for (int b = 0; b < 16; b++) {
			for (int s = 0; s < 16; s++) {
				float bl = b / 15f, sl = s / 15f;
				float blockBrightness = bl / (4f - 3f * bl) * blockFactor, skyBrightness = sl / (4f - 3f * sl) * skyFactor;
				float mix = 0.9f * (2f * bl - 1f) * (2f * bl - 1f);
				float max = 0f;
				for (int c = 0; c < 3; c++) {
					float v = base[c] + sky[c] * skyBrightness + (tint[c] + (1f - tint[c]) * mix) * blockBrightness;
					color[c] = Math.max(0f, Math.min(1f, v));
					max = Math.max(max, color[c]);
				}
				float inverted = 1f - max;
				float scale = max > 0f ? (1f - inverted * inverted * inverted * inverted) / max : 1f;
				for (int c = 0; c < 3; c++) this.lightmap[(b * 16 + s) * 3 + c] = color[c] + (color[c] * scale - color[c]) * gamma;
			}
		}
	}

	public int[] merged() {
		int[] out = new int[(this.opaqueQuads + this.transQuads) * 16];
		System.arraycopy(this.opaque, 0, out, 0, this.opaqueQuads * 16);
		System.arraycopy(this.trans, 0, out, this.opaqueQuads * 16, this.transQuads * 16);
		return out;
	}

	public void build(ServerLevel level, LevelChunk chunk, BlockPos origin) {
		this.level = level;
		this.centerX = chunk.getPos().x();
		this.centerZ = chunk.getPos().z();
		this.originY = origin.getY();
		this.opaqueQuads = 0;
		this.transQuads = 0;
		for (Long2IntOpenHashMap cache : this.tints.values()) cache.clear();
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				this.around[(dz + 1) * 3 + dx + 1] = dx == 0 && dz == 0 ? chunk : level.getChunkSource().getChunkNow(this.centerX + dx, this.centerZ + dz);
			}
		}
		int baseX = this.centerX << 4, baseZ = this.centerZ << 4;
		int minY = level.getMinY(), maxY = level.getMaxY();
		for (int i = 0; i < 256; i++) {
			int y = Math.min(maxY, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, i & 15, i >> 4));
			int stop = Math.max(minY, y - 96);
			while (y > stop && !chunk.getBlockState(this.pos.set(baseX + (i & 15), y, baseZ + (i >> 4))).isSolidRender()) y--;
			this.floors[i] = y;
		}
		BlockModelLighter.enableCaching();
		try {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int top = Math.min(maxY, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z));
					int floor = this.floors[z * 16 + x];
					boolean border = x == 0 || z == 0 || x == 15 || z == 15;
					if (x > 0) floor = Math.min(floor, this.floors[z * 16 + x - 1]);
					if (x < 15) floor = Math.min(floor, this.floors[z * 16 + x + 1]);
					if (z > 0) floor = Math.min(floor, this.floors[(z - 1) * 16 + x]);
					if (z < 15) floor = Math.min(floor, this.floors[(z + 1) * 16 + x]);
					int bottom = floor - (border ? 6 : 1);
					int nearX = baseX + x - origin.getX(), nearZ = baseZ + z - origin.getZ();
					if (nearX * nearX + nearZ * nearZ < 72 * 72) bottom = Math.min(bottom, origin.getY() - 40);
					bottom = Math.max(minY, bottom);
					for (int y = bottom; y <= top; y++) {
						this.pos.set(baseX + x, y, baseZ + z);
						BlockState state = chunk.getBlockState(this.pos);
						if (state.isAir()) continue;
						FluidState fluid = state.getFluidState();
						if (!fluid.isEmpty()) this.fluids.tesselate(this, this.pos, this.liquid, state, fluid);
						if (state.getRenderShape() != RenderShape.MODEL) continue;
						BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
						this.blocks.tesselateBlock(
							ModelBlockRenderer.forceOpaque(this.cutoutLeaves, state) ? this.solid : this.natural, x, y - this.originY, z, this, this.pos, state, model, state.getSeed(this.pos)
						);
					}
				}
			}
			this.sort((this.eyeX - (baseX - origin.getX())) * 128f, this.eyeY * 128f, (this.eyeZ - (baseZ - origin.getZ())) * 128f);
		} finally {
			BlockModelLighter.clearCache();
			this.level = null;
			Arrays.fill(this.around, null);
		}
	}

	private void sort(float ex, float ey, float ez) {
		int n = this.transQuads;
		if (n < 2) return;
		if (this.order.length < n) this.order = new long[n * 2];
		if (this.scratch.length < n * 16) this.scratch = new int[n * 32];
		for (int q = 0; q < n; q++) {
			float cx = 0f, cy = 0f, cz = 0f;
			for (int i = 0; i < 4; i++) {
				int a = this.trans[q * 16 + i * 4], b = this.trans[q * 16 + i * 4 + 1];
				cx += (short) a;
				cy += (short) (a >> 16);
				cz += (short) b;
			}
			float dx = cx * 0.25f - ex, dy = cy * 0.25f - ey, dz = cz * 0.25f - ez;
			long distance = (long) Math.min(4.0e18f, dx * dx + dy * dy + dz * dz);
			this.order[q] = (Long.MAX_VALUE / 2 - distance) / 65536L * 65536L + q;
		}
		Arrays.sort(this.order, 0, n);
		System.arraycopy(this.trans, 0, this.scratch, 0, n * 16);
		for (int q = 0; q < n; q++) System.arraycopy(this.scratch, (int) (this.order[q] & 65535L) * 16, this.trans, q * 16, 16);
	}

	private static int layer(ChunkSectionLayer layer) {
		return layer == ChunkSectionLayer.SOLID ? 0 : layer == ChunkSectionLayer.CUTOUT ? 1 : 2;
	}

	private void quad(int kind, float x, float y, float z, BakedQuad quad, int color, com.mojang.blaze3d.vertex.QuadInstance instance, int brightness, int light) {
		boolean translucent = kind == 2;
		if (translucent) {
			if ((this.transQuads + 1) * 16 > this.trans.length) this.trans = Arrays.copyOf(this.trans, this.trans.length * 2);
		} else if ((this.opaqueQuads + 1) * 16 > this.opaque.length) {
			this.opaque = Arrays.copyOf(this.opaque, this.opaque.length * 2);
		}
		int[] out = translucent ? this.trans : this.opaque;
		int at = (translucent ? this.transQuads++ : this.opaqueQuads++) * 16;
		int emission = quad.materialInfo() == null ? 0 : quad.materialInfo().lightEmission();
		float red = (color >> 16 & 255) / 255f, green = (color >> 8 & 255) / 255f, blue = (color & 255) / 255f;
		for (int i = 0; i < 4; i++) {
			int coords = instance != null ? instance.getLightCoordsWithEmission(i, emission) : light;
			float shade = (instance != null ? instance.getBrightness(i) & 255 : brightness & 255) / 255f;
			float bl = Math.min(15f, (coords & 0xFFFF) / 16f), sl = Math.min(15f, (coords >>> 16 & 0xFFFF) / 16f);
			int b0 = (int) bl, s0 = (int) sl, b1 = Math.min(15, b0 + 1), s1 = Math.min(15, s0 + 1);
			float bf = bl - b0, sf = sl - s0;
			int packed = 0xFF000000;
			for (int c = 0; c < 3; c++) {
				float low = this.lightmap[(b0 * 16 + s0) * 3 + c] * (1f - sf) + this.lightmap[(b0 * 16 + s1) * 3 + c] * sf;
				float high = this.lightmap[(b1 * 16 + s0) * 3 + c] * (1f - sf) + this.lightmap[(b1 * 16 + s1) * 3 + c] * sf;
				float value = (low * (1f - bf) + high * bf) * shade * (c == 0 ? red : c == 1 ? green : blue);
				packed |= Math.max(0, Math.min(255, Math.round(value * 255f))) << (c * 8);
			}
			Vector3fc v = quad.position(i);
			long uv = quad.packedUV(i);
			int ix = clamp(Math.round((x + v.x()) * 128f)), iy = clamp(Math.round((y + v.y()) * 128f)), iz = clamp(Math.round((z + v.z()) * 128f));
			out[at + i * 4] = (ix & 0xFFFF) | (iy & 0xFFFF) << 16;
			out[at + i * 4 + 1] = (iz & 0xFFFF) | kind << 16;
			out[at + i * 4 + 2] = (Math.round(UVPair.unpackU(uv) * 65535f) & 0xFFFF) | (Math.round(UVPair.unpackV(uv) * 65535f) & 0xFFFF) << 16;
			out[at + i * 4 + 3] = packed;
		}
	}

	private static int clamp(int v) {
		return Math.max(-32768, Math.min(32767, v));
	}

	@Override
	public BlockState getBlockState(BlockPos at) {
		int dx = (at.getX() >> 4) - this.centerX, dz = (at.getZ() >> 4) - this.centerZ;
		if (dx < -1 || dx > 1 || dz < -1 || dz > 1) return Blocks.AIR.defaultBlockState();
		LevelChunk chunk = this.around[(dz + 1) * 3 + dx + 1];
		return chunk == null ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(at);
	}

	@Override
	public FluidState getFluidState(BlockPos at) {
		return this.getBlockState(at).getFluidState();
	}

	@Override
	public BlockEntity getBlockEntity(BlockPos at) {
		return null;
	}

	@Override
	public LevelLightEngine getLightEngine() {
		return this.level.getLightEngine();
	}

	@Override
	public CardinalLighting cardinalLighting() {
		return CardinalLighting.DEFAULT;
	}

	@Override
	public int getBlockTint(BlockPos at, ColorResolver resolver) {
		Long2IntOpenHashMap cache = this.tints.computeIfAbsent(resolver, r -> {
			Long2IntOpenHashMap map = new Long2IntOpenHashMap();
			map.defaultReturnValue(Integer.MIN_VALUE);
			return map;
		});
		long key = (long) at.getX() << 32 | at.getZ() & 0xFFFFFFFFL;
		int known = cache.get(key);
		if (known != Integer.MIN_VALUE) return known;
		int red = 0, green = 0, blue = 0, count = 0;
		for (int dz = -this.blend; dz <= this.blend; dz++) {
			for (int dx = -this.blend; dx <= this.blend; dx++) {
				this.probe.set(at.getX() + dx, at.getY(), at.getZ() + dz);
				int color = resolver.getColor(this.level.getBiome(this.probe).value(), this.probe.getX(), this.probe.getZ());
				red += color >> 16 & 255;
				green += color >> 8 & 255;
				blue += color & 255;
				count++;
			}
		}
		int result = 0xFF000000 | (red / count) << 16 | (green / count) << 8 | blue / count;
		cache.put(key, result);
		return result;
	}

	@Override
	public int getHeight() {
		return this.level.getHeight();
	}

	@Override
	public int getMinY() {
		return this.level.getMinY();
	}
}
