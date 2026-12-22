package multi;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

public final class SwitchListener implements LevelLoadListener {
	public volatile LevelLoadListener delegate;

	@Override
	public void start(LevelLoadListener.Stage stage, int totalChunks) {
		LevelLoadListener d = this.delegate;
		if (d != null) d.start(stage, totalChunks);
	}

	@Override
	public void update(LevelLoadListener.Stage stage, int currentChunks, int totalChunks) {
		LevelLoadListener d = this.delegate;
		if (d != null) d.update(stage, currentChunks, totalChunks);
	}

	@Override
	public void finish(LevelLoadListener.Stage stage) {
		LevelLoadListener d = this.delegate;
		if (d != null) d.finish(stage);
	}

	@Override
	public void updateFocus(ResourceKey<Level> dimension, ChunkPos chunkPos) {
		LevelLoadListener d = this.delegate;
		if (d != null) d.updateFocus(dimension, chunkPos);
	}
}
