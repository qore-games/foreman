package games.qore.foreman.client.mixin;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The connection's netty channel, where client_lag puts its handler. */
@Mixin(Connection.class)
public interface ConnectionChannelAccessor {
    @Accessor("channel")
    Channel foreman$channel();
}
