package multi;

import com.mojang.blaze3d.platform.Window;
import multi.mixin.PanoramaAccess;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class WallScreen extends Screen {
	private static final Identifier FRAME = Identifier.withDefaultNamespace("widget/button");
	private static final Identifier FRAME_HOVERED = Identifier.withDefaultNamespace("widget/button_highlighted");
	private static final Identifier FRAME_WAITING = Identifier.withDefaultNamespace("widget/button_disabled");
	private static final Identifier LOCK = Identifier.withDefaultNamespace("widget/locked_button");
	private static final Identifier BAR_BACK = Identifier.withDefaultNamespace("hud/experience_bar_background");
	private static final Identifier BAR_FILL = Identifier.withDefaultNamespace("hud/experience_bar_progress");
	private long openedAt;
	private int hovered = -1;
	private int pressed = -1;
	private final float[] rects = new float[16 * 4];

	public WallScreen() {
		super(Component.empty());
	}

	@Override
	protected void init() {
		if (this.openedAt == 0L) this.openedAt = System.nanoTime();
		this.look();
		Multi.queue.wallOpened();
	}

	@Override
	public void removed() {
		Multi.queue.wallClosed();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public boolean shouldCloseOnEsc() {
		return true;
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor graphics) {
		if (Native.ready()) this.extractPanorama(graphics);
		else super.extractBackground(graphics);
	}

	static void fit(Window window) {
		Native.resize(window.getWidth(), window.getHeight(), Math.max(1f, window.getWidth() / (float) Math.max(1, window.getScreenWidth())));
	}

	private void look() {
		Native.look(this.minecraft.getWindow().getGuiScale(), -((PanoramaAccess) this.minecraft.gameRenderer.panorama()).multi$spin());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		Window window = this.minecraft.getWindow();
		float nx = graphics.mouseX() / (float) Math.max(1, graphics.guiWidth());
		float ny = graphics.mouseY() / (float) Math.max(1, graphics.guiHeight());
		if (Native.ready()) {
			fit(window);
			this.look();
			this.hovered = Multi.queue.joining() ? -1 : Native.pointer(nx, ny);
			return;
		}
		int n = Multi.queue.size();
		this.layout(n, this.width, this.height);
		this.hovered = -1;
		for (int i = 0; i < n; i++) {
			int x0 = (int) this.rects[i * 4], y0 = (int) this.rects[i * 4 + 1], x1 = (int) this.rects[i * 4 + 2], y1 = (int) this.rects[i * 4 + 3];
			boolean over = graphics.mouseX() >= x0 && graphics.mouseX() < x1 && graphics.mouseY() >= y0 && graphics.mouseY() < y1;
			if (over) this.hovered = i;
			QueuedWorld w = Multi.queue.get(i);
			boolean ready = w != null && w.state == QueuedWorld.READY;
			graphics.blitSprite(GuiPipeline.TEXTURED, over ? FRAME_HOVERED : ready ? FRAME : FRAME_WAITING, x0, y0, x1 - x0, y1 - y0);
			if (w != null && w.locked) graphics.blitSprite(GuiPipeline.TEXTURED, LOCK, x1 - 24, y0 + 4, 20, 20);
			if (w != null && !ready) {
				int width = Math.min(182, x1 - x0 - 12), left = (x0 + x1 - width) / 2, filled = (int) (width * w.progress);
				graphics.blitSprite(GuiPipeline.TEXTURED, BAR_BACK, 182, 5, 0, 0, left, y1 - 11, width, 5);
				if (filled > 0) graphics.blitSprite(GuiPipeline.TEXTURED, BAR_FILL, 182, 5, 0, 0, left, y1 - 11, filled, 5);
			}
		}
	}

	private void layout(int n, float w, float h) {
		float m = Math.min(w, h), pad = m * 0.075f, gap = m * 0.03f, aspect = 1.6f;
		int bestC = 1;
		float bestW = 0;
		for (int c = 1; c <= n; c++) {
			int rows = (n + c - 1) / c;
			float tw = Math.min((w - 2 * pad - (c - 1) * gap) / c, (h - 2 * pad - (rows - 1) * gap) / rows * aspect);
			if (tw > bestW + 0.5f) {
				bestW = tw;
				bestC = c;
			}
		}
		int rows = (n + bestC - 1) / bestC;
		float tw = bestW, th = bestW / aspect, gridH = rows * th + (rows - 1) * gap;
		for (int i = 0; i < n && i < 16; i++) {
			int row = i / bestC, col = i % bestC;
			int inRow = row == rows - 1 ? n - row * bestC : bestC;
			float rowW = inRow * tw + (inRow - 1) * gap;
			float x = (w - rowW) * 0.5f + col * (tw + gap), y = (h - gridH) * 0.5f + row * (th + gap);
			this.rects[i * 4] = x;
			this.rects[i * 4 + 1] = y;
			this.rects[i * 4 + 2] = x + tw;
			this.rects[i * 4 + 3] = y + th;
		}
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (Multi.queue.joining()) return true;
		this.pressed = this.hovered;
		Native.press(this.pressed);
		return true;
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		int slot = this.pressed;
		this.pressed = -1;
		Native.press(-1);
		if (Multi.queue.joining() || slot < 0 || slot != this.hovered) return true;
		QueuedWorld world = Multi.queue.get(slot);
		if (world == null) return true;
		if (event.isRightMouse() || event.hasShiftDown()) {
			Multi.queue.toggleLock(world);
		} else if (event.isMiddleMouse()) {
			Native.sound(3, WorldQueue.pitch(slot) + 5f, 0f);
			Multi.queue.discard(slot, 0.12f);
		} else if (event.isLeftMouse()) {
			if (world.playable()) Multi.queue.play(this.minecraft, world);
			else Native.sound(2, WorldQueue.pitch(slot) - 4f, 0f);
		}
		return true;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (Multi.queue.joining() || event.repeat()) return true;
		boolean fresh = System.nanoTime() - this.openedAt < 450_000_000L;
		if (fresh && (Multi.wallKey.matches(event) || Multi.resetKey.matches(event))) return true;
		if (Multi.wallKey != null && Multi.wallKey.matches(event)) {
			this.onClose();
			return true;
		}
		if (Multi.resetKey != null && Multi.resetKey.matches(event)) {
			Multi.queue.resetAll();
			return true;
		}
		if (event.isConfirmation() && this.hovered >= 0) {
			QueuedWorld world = Multi.queue.get(this.hovered);
			if (world != null && world.playable()) Multi.queue.play(this.minecraft, world);
			return true;
		}
		return super.keyPressed(event);
	}
}
