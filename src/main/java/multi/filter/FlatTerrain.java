package multi.filter;

import com.mojang.serialization.MapCodec;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseColumn;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

final class FlatTerrain extends ChunkGenerator {
	private final ChunkGenerator real;
	private final int surface;

	FlatTerrain(ChunkGenerator real, int surface) {
		super(real.getBiomeSource());
		this.real = real;
		this.surface = surface;
	}

	@Override
	protected MapCodec<? extends ChunkGenerator> codec() {
		throw new UnsupportedOperationException();
	}

	@Override
	public void spawnOriginalMobs(WorldGenRegion region) {
		throw new UnsupportedOperationException();
	}

	@Override
	public int getGenDepth() {
		return this.real.getGenDepth();
	}

	@Override
	public CompletableFuture<ChunkAccess> buildTerrain(
		ChunkAccess chunk, Blender blender, RandomState randomState, StructureManager structureManager, WorldGenRegion carverBiomeRegion, Set<Holder<Biome>> possibleBiomes
	) {
		throw new UnsupportedOperationException();
	}

	@Override
	public int getSeaLevel() {
		return this.real.getSeaLevel();
	}

	@Override
	public int getMinY() {
		return this.real.getMinY();
	}

	@Override
	public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor height, RandomState randomState) {
		NoiseColumn column = new NoiseColumn(height.getMinY(), height.getHeight());
		for (int y = height.getMinY(); y <= this.surface; y++) column.setSolid(y);
		return column;
	}

	@Override
	public void addDebugScreenInfo(BiConsumer<String, String> addFact, RandomState randomState, BlockPos feetPos, SamplerContext samplerContext) {
	}
}
