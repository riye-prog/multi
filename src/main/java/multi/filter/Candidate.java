package multi.filter;

import java.util.List;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;

public record Candidate(long seed, List<Target> targets, Nether nether, double score) {
	public record Nether(String summary, List<Target> structures) {
		public static final Nether NONE = new Nether("", List.of());
	}

	public record Target(SpawnType type, ResourceKey<Structure> structure, ChunkPos start, BoundingBox box, boolean predicted, Nether nether, double score) {
		public double distance(double x, double z) {
			double dx = (this.box.minX() + this.box.maxX()) * 0.5 - x;
			double dz = (this.box.minZ() + this.box.maxZ()) * 0.5 - z;
			return Math.sqrt(dx * dx + dz * dz);
		}
	}
}
