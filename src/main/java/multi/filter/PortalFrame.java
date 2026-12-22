package multi.filter;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;

public record PortalFrame(boolean readable, int missing, int crying, boolean alongX, int plane, int minU, int maxU, int minY, int maxY) {
	public static final int OTHER = 0, OBSIDIAN = 1, CRYING = 2;

	public static PortalFrame read(Iterable<BlockPos> frameBlocks, Function<BlockPos, Integer> cell) {
		Map<Integer, Integer> byX = new HashMap<>();
		Map<Integer, Integer> byZ = new HashMap<>();
		for (BlockPos pos : frameBlocks) {
			byX.merge(pos.getX(), 1, Integer::sum);
			byZ.merge(pos.getZ(), 1, Integer::sum);
		}
		if (byX.isEmpty()) return new PortalFrame(false, 0, 0, true, 0, 0, 0, 0, 0);
		Map.Entry<Integer, Integer> planeX = byX.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
		Map.Entry<Integer, Integer> planeZ = byZ.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
		boolean alongX = planeZ.getValue() >= planeX.getValue();
		int plane = alongX ? planeZ.getKey() : planeX.getKey();
		int minU = Integer.MAX_VALUE, maxU = Integer.MIN_VALUE, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
		for (BlockPos pos : frameBlocks) {
			if ((alongX ? pos.getZ() : pos.getX()) != plane) continue;
			int u = alongX ? pos.getX() : pos.getZ();
			minU = Math.min(minU, u);
			maxU = Math.max(maxU, u);
			minY = Math.min(minY, pos.getY());
			maxY = Math.max(maxY, pos.getY());
		}
		if (maxU - minU < 3 || maxY - minY < 4) return new PortalFrame(false, 0, 0, alongX, plane, minU, maxU, minY, maxY);
		int missing = 0;
		int crying = 0;
		for (int u = minU; u <= maxU; u++) {
			for (int y = minY; y <= maxY; y++) {
				boolean edgeU = u == minU || u == maxU;
				boolean edgeY = y == minY || y == maxY;
				if (edgeU == edgeY) continue;
				int state = cell.apply(alongX ? new BlockPos(u, y, plane) : new BlockPos(plane, y, u));
				if (state == CRYING) crying++;
				else if (state != OBSIDIAN) missing++;
			}
		}
		return new PortalFrame(true, missing, crying, alongX, plane, minU, maxU, minY, maxY);
	}

	public String problem(int spareObsidian) {
		if (!this.readable) return "portal frame too broken to rebuild";
		if (this.crying > 0) return this.crying + " crying obsidian in the frame";
		if (this.missing > spareObsidian) return "frame needs " + this.missing + " obsidian, chest has " + spareObsidian;
		return null;
	}
}
