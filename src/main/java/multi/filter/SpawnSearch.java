package multi.filter;

import java.util.List;
import java.util.function.BiPredicate;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SpawnTargetPoint;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

final class SpawnSearch {
	private static final long FITNESS_SCALE = 2048L * 2048L;

	private final List<SpawnTargetPoint> targets;
	private DensitySamplerSet samplers;
	private long bestTotal;
	private int bestX;
	private int bestZ;
	long samples;

	SpawnSearch(NoiseBasedChunkGenerator generator) {
		this.targets = generator.generatorSettings().value().spawnTarget();
	}

	ChunkPos find(RandomState state, BiPredicate<Integer, Integer> worthFinishing) {
		this.samplers = state.samplersWithContext(SamplerContext.builder().enableCaches().build());
		this.bestX = 0;
		this.bestZ = 0;
		this.bestTotal = this.fitness(0, 0) * FITNESS_SCALE;
		this.radial(2048.0F, 512.0F);
		if (!worthFinishing.test(this.bestX, this.bestZ)) return null;
		this.radial(512.0F, 32.0F);
		return new ChunkPos(this.bestX >> 4, this.bestZ >> 4);
	}

	private void radial(float maxRadius, float increment) {
		float angle = 0.0F;
		float radius = increment;
		int originX = this.bestX;
		int originZ = this.bestZ;
		while (radius <= maxRadius) {
			int x = originX + (int) (Math.sin(angle) * radius);
			int z = originZ + (int) (Math.cos(angle) * radius);
			long bias = (long) x * x + (long) z * z;
			if (bias < this.bestTotal) {
				long total = this.fitness(x, z) * FITNESS_SCALE + bias;
				if (total < this.bestTotal) {
					this.bestTotal = total;
					this.bestX = x;
					this.bestZ = z;
				}
			}
			angle += increment / radius;
			if (angle > Math.PI * 2) {
				angle = 0.0F;
				radius += increment;
			}
		}
	}

	private long fitness(int blockX, int blockZ) {
		this.samples++;
		int x = QuartPos.toBlock(QuartPos.fromBlock(blockX));
		int z = QuartPos.toBlock(QuartPos.fromBlock(blockZ));
		long best = Long.MAX_VALUE;
		for (SpawnTargetPoint point : this.targets) best = Math.min(best, point.sampleFitness(this.samplers, x, 0, z));
		return best;
	}
}
