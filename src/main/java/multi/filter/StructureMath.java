package multi.filter;

public final class StructureMath {
	public static final long MASK48 = (1L << 48) - 1;
	private static final long MULTIPLIER = 0x5DEECE66DL;

	public record Spread(int spacing, int separation, int salt, boolean triangular) {
	}

	private long state;

	private void seed(long value) {
		this.state = (value ^ MULTIPLIER) & MASK48;
	}

	private int next(int bits) {
		this.state = (this.state * MULTIPLIER + 11L) & MASK48;
		return (int) (this.state >>> (48 - bits));
	}

	private int nextInt(int bound) {
		if ((bound & -bound) == bound) return (int) ((long) bound * this.next(31) >> 31);
		int bits;
		int value;
		do {
			bits = this.next(31);
			value = bits % bound;
		} while (bits - value + (bound - 1) < 0);
		return value;
	}

	private long nextLong() {
		return ((long) this.next(32) << 32) + this.next(32);
	}

	public int candidateX;
	public int candidateZ;

	public void candidate(long seed, Spread spread, int regionX, int regionZ) {
		this.seed(regionX * 341873128712L + regionZ * 132897987541L + seed + spread.salt());
		int limit = spread.spacing() - spread.separation();
		int x = spread.triangular() ? (this.nextInt(limit) + this.nextInt(limit)) / 2 : this.nextInt(limit);
		int z = spread.triangular() ? (this.nextInt(limit) + this.nextInt(limit)) / 2 : this.nextInt(limit);
		this.candidateX = regionX * spread.spacing() + x;
		this.candidateZ = regionZ * spread.spacing() + z;
	}

	private void largeFeature(long seed, int chunkX, int chunkZ) {
		this.seed(seed);
		long xScale = this.nextLong();
		long zScale = this.nextLong();
		this.seed(chunkX * xScale ^ chunkZ * zScale ^ seed);
	}

	public static final int FORTRESS = -1;

	public int netherComplex(long seed, int chunkX, int chunkZ) {
		this.largeFeature(seed, chunkX, chunkZ);
		if (this.nextInt(5) < 2) return FORTRESS;
		this.largeFeature(seed, chunkX, chunkZ);
		this.nextInt(4);
		return this.nextInt(4);
	}
}
