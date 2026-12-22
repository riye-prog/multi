package multi;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

final class Handoff {
	private static final long MS = 1_000_000L;
	private static final long LONGEST_HOLD = 4000 * MS;
	private static final long ROUGH_FRAME = 28 * MS;
	private static final long SMOOTH_FOR = 200 * MS;
	private static final long FADE = 600 * MS;

	final QueuedWorld world;
	private final long started = System.nanoTime();
	private long entered;
	private long revealed;
	private long lastFrame;
	private long lastRough;
	private long worstFrame;
	private long chunksSince;
	private int chunks = -1;
	private int builtTicks;

	Handoff(QueuedWorld world) {
		this.world = world;
	}

	boolean entered() {
		return this.entered != 0L;
	}

	boolean faded() {
		return this.revealed != 0L && System.nanoTime() - this.revealed > FADE;
	}

	void frame(Minecraft mc) {
		if (mc.level == null || mc.player == null) return;
		if (this.entered == 0L) {
			if (mc.gui.screen() != null) return;
			this.entered = System.nanoTime();
			this.lastRough = this.entered;
		}
		long now = System.nanoTime();
		if (this.lastFrame != 0L) {
			long gap = now - this.lastFrame;
			if (gap > ROUGH_FRAME) this.lastRough = now;
			this.worstFrame = Math.max(this.worstFrame, gap);
		}
		this.lastFrame = now;
		Camera camera = mc.gameRenderer.mainCamera();
		BlockPos origin = this.world.origin();
		if (!camera.isInitialized() || origin == null) return;
		Vec3 eye = camera.position();
		WallScreen.fit(mc.getWindow());
		Native.camera(
			this.world.slot, (float) (eye.x - origin.getX()), (float) (eye.y - origin.getY()), (float) (eye.z - origin.getZ()), camera.yRot(), camera.xRot(), camera.getFov()
		);
	}

	boolean ready(Minecraft mc) {
		long now = System.nanoTime();
		Screen screen = mc.gui.screen();
		if (this.entered == 0L) {
			boolean lost = mc.level == null && !(screen instanceof LevelLoadingScreen) && now - this.started > 400 * MS;
			return lost || now - this.started > 20_000 * MS;
		}
		if (mc.level == null || screen != null || mc.options.keyAttack.isDown() || mc.options.keyUse.isDown()) return true;
		this.builtTicks = this.built(mc, now) ? this.builtTicks + 1 : 0;
		if (this.builtTicks >= 3 && now - this.lastRough > SMOOTH_FOR) return true;
		return now - this.entered > LONGEST_HOLD;
	}

	void reveal() {
		this.revealed = System.nanoTime();
		if (this.entered == 0L) return;
		Multi.LOG.info(
			"multi: world opened after {} ms, shown {} ms later with {} chunks, terrain {}, roughest hidden frame {} ms",
			(this.entered - this.started) / MS, (this.revealed - this.entered) / MS, this.chunks, this.builtTicks >= 3 ? "complete" : "still building", this.worstFrame / MS
		);
	}

	private boolean built(Minecraft mc, long now) {
		int loaded = mc.level.getChunkSource().getLoadedChunksCount();
		if (loaded != this.chunks) {
			this.chunks = loaded;
			this.chunksSince = now;
			return false;
		}
		int side = mc.options.getEffectiveRenderDistance() * 2 + 1;
		if (loaded < side * side * 3 / 4 && now - this.chunksSince < 1000 * MS) return false;
		if (!mc.levelRenderer.hasRenderedAllSections()) return false;
		for (SectionRenderDispatcher.RenderSection section : mc.levelRenderer.visibleSections()) {
			if (section.getSectionMesh() == CompiledSectionMesh.UNCOMPILED) return false;
		}
		return true;
	}
}
