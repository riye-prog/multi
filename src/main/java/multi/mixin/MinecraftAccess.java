package multi.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Minecraft.class)
public interface MinecraftAccess {
	@Accessor("singleplayerServer")
	void multi$setSingleplayerServer(IntegratedServer server);

	@Accessor("pendingConnection")
	void multi$setPendingConnection(Connection connection);

	@Accessor("isLocalServer")
	void multi$setLocalServer(boolean local);
}
