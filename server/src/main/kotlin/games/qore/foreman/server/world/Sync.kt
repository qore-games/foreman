package games.qore.foreman.server.world

import games.qore.foreman.server.Foreman
import games.qore.foreman.server.mcp.Caller
import org.bukkit.Bukkit
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

object Sync {
    /** Runs [block] on the server thread and waits for it, acting for the same [Caller] in the same tool call. MCP requests arrive on HTTP threads. */
    fun <T> main(block: () -> T): T {
        if (Bukkit.isPrimaryThread()) return block()
        val caller = Caller.current()
        val call = Caller.call()
        try {
            return Bukkit.getScheduler().callSyncMethod(Foreman.instance, Callable { Caller.acting(caller, call, block) }).get(120, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
