package games.qore.foreman.client.link

import games.qore.foreman.client.mcp.ClientMcp
import games.qore.foreman.client.mcp.ClientTool
import games.qore.foreman.client.mcp.ClientTools
import games.qore.foreman.client.mcp.ToolFailure
import games.qore.foreman.client.mixin.ConnectionChannelAccessor
import games.qore.foreman.client.util.int
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/**
 * A slow connection on demand (`client_lag`), for netcode tests: lag compensation, interpolation, what a player far
 * from the server sees. Every packet both ways, keep-alives included, is held half the added round trip each way plus
 * up to the jitter, in order (as TCP keeps it), so the server measures the added ping and the world reaches the player
 * that much late, as from an ordinary slow client. A netty handler at the head of the connection's pipeline (the bytes
 * as they go on the wire); set to 0 it stops adding delay once what it holds went through, and a disconnect ends it.
 *
 * Unlike the burst and ping profiles ([OutboundProfiles]), it also delays what the server sends and what keeps the
 * connection alive, and it stays until changed: it is the client's link, not a test step's. It needs the same opt-in
 * as they do (a server with Foreman giving the player `foreman.test`).
 */
object LagSimulator {
    private const val NAME = "foreman_lag"
    private const val MAX_MS = 2000

    /** Added round trip and jitter, read by the handler on the connection's thread */
    @Volatile
    var rttMs = 0
        private set

    @Volatile
    var jitterMs = 0
        private set

    fun init() {
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            rttMs = 0
            jitterMs = 0
        }
        ClientMcp.register(ClientTool(
            "client_lag",
            "Simulates a slow connection: adds `ping_ms` of round trip to this client's link to the server (half each " +
                "way, every packet both ways, keep-alives included, so the server measures it as the player's ping) plus " +
                "up to `jitter_ms` more per packet, order kept. Stays until changed (0 turns it off) or the client " +
                "disconnects. For netcode tests: lag compensation, interpolation, what a far player sees. Needs a server " +
                "running Foreman that gives you foreman.test. Returns the setting and the ping the server reports for you.",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("ping_ms", buildJsonObject { put("type", "integer"); put("description", "Added round trip in ms, 0 to $MAX_MS (0: off)") })
                    put("jitter_ms", buildJsonObject { put("type", "integer"); put("description", "Up to this much more per packet, each way (default 0)") })
                })
                put("required", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("ping_ms")) })
            },
            enabled = { it.allowCommands },
            group = "Network",
        ) { _, args ->
            val ping = args["ping_ms"].int() ?: throw ToolFailure("ping_ms: the added round trip in ms (0: off)")
            val jitter = args["jitter_ms"].int() ?: 0
            listOf(ClientMcp.text(set(ping, jitter)))
        })
    }

    /** Sets the added round trip and jitter on the current connection. */
    fun set(ping: Int, jitter: Int): String {
        if (ping !in 0..MAX_MS || jitter !in 0..MAX_MS) throw ToolFailure("ping_ms and jitter_ms: 0 to $MAX_MS")
        val (channel, reported) = ClientTools.onClient {
            val connection = Minecraft.getInstance().connection ?: throw ToolFailure("Not connected to a server")
            if ((ping > 0 || jitter > 0) && !Bridge.testing) {
                throw ToolFailure("This server doesn't allow it: it needs Foreman and foreman.test for you (like test network profiles)")
            }
            val self = connection.getPlayerInfo(Minecraft.getInstance().player?.uuid ?: throw ToolFailure("Not in a world"))
            ((connection.connection as ConnectionChannelAccessor).`foreman$channel`() ?: throw ToolFailure("No network channel (a memory connection?)")) to self?.latency
        }
        rttMs = ping
        jitterMs = jitter
        channel.eventLoop().execute {
            if (channel.pipeline().get(NAME) == null && (ping > 0 || jitter > 0)) channel.pipeline().addFirst(NAME, LagHandler())
        }
        val now = reported?.let { " The server reported a ping of $it ms before this (it measures again every few seconds)." } ?: ""
        return if (ping == 0 && jitter == 0) "No added lag: what was held goes through in order, then packets go straight.$now"
        else "Adding $ping ms of round trip (${ping / 2} ms each way)" + (if (jitter > 0) " + up to $jitter ms per packet" else "") + ".$now"
    }

    /**
     * Holds each read and write until its time: half the round trip plus the jitter after it came, never before the one
     * ahead of it (order kept). Event loop thread only. A read let go late carries its own read-complete; a direct one
     * the socket's.
     */
    private class LagHandler : ChannelDuplexHandler() {
        private var readsDue = 0L
        private var writesDue = 0L
        private var readsHeld = 0
        private var writesHeld = 0

        private fun due(after: Long): Long {
            val now = System.nanoTime()
            val half = rttMs * 500_000L
            val jitter = jitterMs.let { if (it > 0) ThreadLocalRandom.current().nextLong(it * 1_000_000L + 1) else 0L }
            return maxOf(after, now + half + jitter)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            val at = due(readsDue)
            readsDue = at
            val wait = at - System.nanoTime()
            if (wait <= 0 && readsHeld == 0) {
                ctx.fireChannelRead(msg)
                return
            }
            readsHeld++
            ctx.executor().schedule({
                readsHeld--
                ctx.fireChannelRead(msg)
                ctx.fireChannelReadComplete()
            }, wait.coerceAtLeast(0), TimeUnit.NANOSECONDS)
        }

        override fun channelReadComplete(ctx: ChannelHandlerContext) {
            if (readsHeld == 0) ctx.fireChannelReadComplete()
        }

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            val at = due(writesDue)
            writesDue = at
            val wait = at - System.nanoTime()
            if (wait <= 0 && writesHeld == 0) {
                ctx.write(msg, promise)
                return
            }
            writesHeld++
            ctx.executor().schedule({
                writesHeld--
                ctx.writeAndFlush(msg, promise)
            }, wait.coerceAtLeast(0), TimeUnit.NANOSECONDS)
        }

        override fun flush(ctx: ChannelHandlerContext) {
            // held writes flush themselves when they go
            if (writesHeld == 0) ctx.flush()
        }
    }
}
