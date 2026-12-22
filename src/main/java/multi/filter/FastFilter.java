package multi.filter;

import java.util.List;

public final class FastFilter {
	public static final List<String> BASTION_KINDS = List.of("housing", "stables", "treasure", "bridge");
	static final int BASTION_EXTENT = 80;
	static final int FORTRESS_EXTENT = 128;
	static final int SPAWN_STRUCTURE_EXTENT = 64;

	private final StructureMath.Spread nether;
	private final List<StructureMath.Spread> spawns;
	private final boolean needBastion;
	private final boolean needFortress;
	private final boolean[] bastionKinds = new boolean[4];
	private final long bastionReach;
	private final long fortressReach;
	private final long overworldReach;

	public FastFilter(StructureMath.Spread nether, List<StructureMath.Spread> spawns, FilterConfig cfg, int spawnRange) {
		this.nether = nether;
		this.spawns = spawns;
		this.needBastion = cfg.nether && cfg.bastionDistance > 0 && !cfg.bastionTypes.isEmpty();
		this.needFortress = cfg.nether && cfg.fortressDistance > 0;
		for (int i = 0; i < 4; i++) this.bastionKinds[i] = cfg.bastionTypes.contains(BASTION_KINDS.get(i));
		int entry = ((cfg.spawns.isEmpty() ? 0 : cfg.spawnDistance * 2) + spawnRange) / 8 + 2;
		this.bastionReach = cfg.bastionDistance + entry + BASTION_EXTENT;
		this.fortressReach = cfg.fortressDistance + entry + FORTRESS_EXTENT;
		this.overworldReach = spawnRange + cfg.spawnDistance + SPAWN_STRUCTURE_EXTENT;
	}

	public boolean test(long seed, StructureMath math) {
		if (this.needBastion || this.needFortress) {
			boolean bastion = !this.needBastion;
			boolean fortress = !this.needFortress;
			long reach = Math.max(this.needBastion ? this.bastionReach : 0, this.needFortress ? this.fortressReach : 0);
			int spacing = this.nether.spacing();
			int lowest = Math.floorDiv((int) -(reach >> 4) - 1, spacing);
			int highest = Math.floorDiv((int) (reach >> 4) + 1, spacing);
			for (int rx = lowest; rx <= highest && !(bastion && fortress); rx++) {
				for (int rz = lowest; rz <= highest && !(bastion && fortress); rz++) {
					math.candidate(seed, this.nether, rx, rz);
					int cx = math.candidateX;
					int cz = math.candidateZ;
					long bx = cx * 16L + 8;
					long bz = cz * 16L + 8;
					long squared = bx * bx + bz * bz;
					if (squared > reach * reach) continue;
					int kind = math.netherComplex(seed, cx, cz);
					if (squared <= this.fortressReach * this.fortressReach) fortress = true;
					if (kind != StructureMath.FORTRESS && this.bastionKinds[kind] && squared <= this.bastionReach * this.bastionReach) bastion = true;
				}
			}
			if (!bastion || !fortress) return false;
		}
		if (this.spawns.isEmpty()) return true;
		for (StructureMath.Spread spread : this.spawns) {
			int spacing = spread.spacing();
			int lowest = Math.floorDiv((int) -(this.overworldReach >> 4) - 1, spacing);
			int highest = Math.floorDiv((int) (this.overworldReach >> 4) + 1, spacing);
			for (int rx = lowest; rx <= highest; rx++) {
				for (int rz = lowest; rz <= highest; rz++) {
					math.candidate(seed, spread, rx, rz);
					long bx = math.candidateX * 16L + 8;
					long bz = math.candidateZ * 16L + 8;
					if (bx * bx + bz * bz <= this.overworldReach * this.overworldReach) return true;
				}
			}
		}
		return false;
	}
}
