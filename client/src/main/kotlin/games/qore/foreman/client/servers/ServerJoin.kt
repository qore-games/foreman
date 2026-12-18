package games.qore.foreman.client.servers

import games.qore.foreman.client.link.Bridge
import games.qore.foreman.client.ui.HubScreen
import games.qore.foreman.client.ui.kit.Theme
import games.qore.foreman.client.util.Chat
import games.qore.foreman.client.util.JSON
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConnectScreen
import net.minecraft.client.gui.screens.DisconnectedScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.multiplayer.ServerData
import net.minecraft.client.multiplayer.ServerList
import net.minecraft.client.multiplayer.resolver.ServerAddress
import net.minecraft.network.chat.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Joining a server of the [ServerDirectory]. A stopped one is started first (the list's `start`) and joined once it
 * runs, and so is the server it's reached through (its `via`, a proxy) when that one is stopped. From a server reached at the same address or through the same proxy, its `then` command alone moves the player
 * (no reconnect); otherwise the client leaves, connects to its address, and runs `then` once in game unless the
 * server's Foreman says the player landed on it. One join at a time; [status] says how the last one went.
 */
object ServerJoin {
    enum class Phase { STARTING, CONNECTING, LANDING }

    class Pending(val id: String, val label: String, var phase: Phase, val parent: Screen?) {
        var since = System.currentTimeMillis()
        /** Ticks before the connection starts, once the client left its server. */
        var connectIn = 0
        var address = ""
        /** Its state left `stopped` since the start was asked: stopped again, it failed. */
        var moving = false
        /** The same for the server it's reached through, and when its start was asked (0: not by us). */
        var gateMoving = false
        var gateAsked = 0L
        /** It waited for a start: a server that just runs may not take players yet (a proxy learning its servers). */
        var started = false
        var retries = 0
    }

    /** Connections tried again, 2 s apart, after a start this join waited for. */
    private const val RETRIES = 5

    @Volatile
    var pending: Pending? = null
        private set
    /** The last outcome, for the page: its text and color. */
    var status: Pair<String, Int>? = null
        private set
    private val http by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build() }

    fun init() {
        ClientTickEvents.END_CLIENT_TICK.register { if (pending != null) tick(it) }
        ClientPlayConnectionEvents.JOIN.register { _, _, _ ->
            pending?.takeIf { it.phase == Phase.CONNECTING }?.let { it.phase = Phase.LANDING; it.since = System.currentTimeMillis() }
        }
    }

    /** Joins [entry], starting it first when it's stopped; [parent]: the screen a failed connection goes back to. */
    fun join(entry: ServerDirectory.Entry, parent: Screen?) {
        status = null
        when {
            entry.running -> proceed(entry, parent)
            entry.state == "starting" -> wait(entry, parent, moving = true)
            entry.stopped && "start" in entry.actions -> {
                wait(entry, parent, moving = false)
                act(entry, "start")
            }
            else -> report("${entry.label} is ${entry.state}: it can't be joined now", Theme.WARN)
        }
    }

    fun cancel() {
        pending = null
        status = "Join cancelled" to Theme.MUTED
    }

    /** The server [entry] is reached through (its `join.via`), when the list has it. */
    fun gateway(entry: ServerDirectory.Entry): ServerDirectory.Entry? =
        entry.join?.via?.takeIf { it != entry.id }?.let(ServerDirectory::entry)

    /** Asks the list's program to [action] (`start`, `stop`, `restart`, `rebuild`) [entry]; the list shows the state that follows. */
    fun act(entry: ServerDirectory.Entry, action: String) {
        val snapshot = ServerDirectory.current()
        val control = snapshot.doc?.control ?: return report("The list takes no actions", Theme.WARN)
        val uri = runCatching { URI(control.url) }.getOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }
            ?: return report("The list's control isn't an http address: ${control.url}", Theme.ERROR)
        val body = buildJsonObject { put("server", entry.id); put("action", action) }.toString()
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
            .apply { control.token?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        if (pending?.id != entry.id) status = "${verb(action)} ${entry.label}…" to Theme.MUTED
        val source = snapshot.doc.source ?: "the list's program"
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete { response, error ->
            val problem = when {
                error != null -> "couldn't reach $source (${error.cause?.message ?: error.message})"
                response.statusCode() !in 200..299 -> errorOf(response.body()) ?: "$source answered HTTP ${response.statusCode()}"
                else -> null
            }
            Minecraft.getInstance().execute {
                val starting = pending?.takeIf { it.phase == Phase.STARTING && (it.id == entry.id || it.gateAsked > 0 && ServerDirectory.entry(it.id)?.join?.via == entry.id) }
                when {
                    problem == null -> if (starting == null) status = "${verb(action)} ${entry.label}" to Theme.OK
                    starting != null -> fail("Couldn't start ${entry.label}: $problem")
                    else -> report("Couldn't $action ${entry.label}: $problem", Theme.ERROR)
                }
            }
        }
    }

    /**
     * Whether the player is on [entry]: its port is the one the server's Foreman reports, or its own address was joined.
     * A stopped one never is (servers that never run together may share a port).
     */
    fun here(entry: ServerDirectory.Entry): Boolean {
        val minecraft = Minecraft.getInstance()
        if (minecraft.level == null || entry.stopped) return false
        val port = Bridge.hello?.port
        if (port != null && entry.port != null) return port == entry.port
        val join = entry.join ?: return false
        return join.then == null && join.via == null && minecraft.currentServer?.ip?.let(::normalize) == normalize(join.address)
    }

    /** Whether [entry] is reached at the address the player is on, or through the same proxy as it. */
    private fun sameNetwork(entry: ServerDirectory.Entry): Boolean {
        val current = Minecraft.getInstance().currentServer?.ip?.let(::normalize) ?: return false
        val join = entry.join ?: return false
        if (normalize(join.address) == current) return true
        val via = join.via ?: return false
        return ServerDirectory.current().doc?.servers.orEmpty()
            .any { (it.id == via || it.join?.via == via) && it.join?.address?.let(::normalize) == current }
    }

    private fun proceed(entry: ServerDirectory.Entry, parent: Screen?) {
        val minecraft = Minecraft.getInstance()
        val join = entry.join ?: return fail("The list doesn't say how to join ${entry.label}")
        val inGame = minecraft.level != null
        if (inGame && here(entry)) return done("You're on ${entry.label}")
        if (inGame && sameNetwork(entry)) {
            join.then?.let(::send)
            return done(if (join.then != null) "Moving to ${entry.label}" else "You're on ${entry.label}")
        }
        val gate = gateway(entry)
        if (gate != null && !gate.running) {
            return when {
                gate.state == "starting" -> wait(entry, parent, moving = true)
                gate.stopped && "start" in gate.actions -> wait(entry, parent, moving = true)
                else -> fail("${entry.label} is reached through ${gate.label}, which is ${gate.state}")
            }
        }
        if (!ServerAddress.isValidAddress(join.address)) return fail("${join.address} isn't a server address")
        val next = Pending(entry.id, entry.label, Phase.CONNECTING, parent).also { it.address = join.address; it.started = pending?.takeIf { p -> p.id == entry.id }?.started == true }
        pending = next
        if (inGame) {
            if (minecraft.gui.screen() !is HubScreen) Chat.info("Joining ${entry.label}")
            minecraft.disconnectFromWorld(Component.literal("Joining ${entry.label}"))
            next.connectIn = 2
        } else connect(next)
    }

    private fun connect(p: Pending) {
        val minecraft = Minecraft.getInstance()
        val saved = ServerList(minecraft).apply { load() }.get(p.address)
        val server = saved ?: ServerData(p.label, p.address, ServerData.Type.OTHER).apply { resourcePackStatus = ServerData.ServerPackStatus.ENABLED }
        p.since = System.currentTimeMillis()
        ConnectScreen.startConnecting(p.parent ?: TitleScreen(), minecraft, ServerAddress.parseString(p.address), server, false, null)
    }

    private fun tick(minecraft: Minecraft) {
        val p = pending ?: return
        val waited = System.currentTimeMillis() - p.since
        when (p.phase) {
            Phase.STARTING -> {
                val entry = ServerDirectory.entry(p.id) ?: return fail("${p.label} left the server list")
                val gate = gateway(entry)
                if (!entry.stopped) p.moving = true
                if (gate != null && !gate.stopped) p.gateMoving = true
                when {
                    entry.running && (gate == null || gate.running) -> {
                        if (minecraft.level != null && minecraft.gui.screen() !is HubScreen) Chat.info("${p.label} is ready")
                        proceed(entry, p.parent)
                    }
                    entry.stopped && p.moving -> fail("${p.label} stopped before it was ready")
                    entry.stopped && waited > 20_000 -> fail("${p.label} didn't start")
                    // It runs; the server it's reached through doesn't: started once (the list may start it itself).
                    entry.running && gate != null && gate.stopped -> when {
                        p.gateMoving -> fail("${gate.label} stopped before it was ready")
                        p.gateAsked == 0L && "start" in gate.actions -> {
                            p.gateAsked = System.currentTimeMillis()
                            act(gate, "start")
                            status = "Starting ${gate.label} first: you'll join ${p.label} once it's ready" to Theme.WARN
                        }
                        p.gateAsked == 0L -> fail("${p.label} is reached through ${gate.label}, which is stopped")
                        System.currentTimeMillis() - p.gateAsked > 20_000 -> fail("${gate.label} didn't start")
                    }
                    waited > 6 * 60_000 -> fail("${p.label} still isn't ready after 6 minutes")
                }
            }
            Phase.CONNECTING -> when {
                p.connectIn > 0 -> if (--p.connectIn == 0) connect(p)
                minecraft.gui.screen() is DisconnectedScreen && p.started && p.retries < RETRIES -> {
                    p.retries++
                    p.connectIn = 40
                    status = "${p.label} isn't taking players yet: trying again (${p.retries}/$RETRIES)" to Theme.WARN
                }
                minecraft.gui.screen() is DisconnectedScreen -> fail("Couldn't join ${p.label}")
                waited > 90_000 -> fail("Not in game on ${p.label} after 90 s")
            }
            // In game: the server's Foreman greets the player (or refuses to link them) within a moment.
            Phase.LANDING -> {
                val entry = ServerDirectory.entry(p.id)
                when {
                    entry != null && here(entry) -> done("On ${p.label}")
                    Bridge.hello != null || Bridge.denied != null || waited > 3000 -> {
                        entry?.join?.then?.let(::send)
                        done("On ${p.label}")
                    }
                }
            }
        }
    }

    private fun wait(entry: ServerDirectory.Entry, parent: Screen?, moving: Boolean) {
        pending = Pending(entry.id, entry.label, Phase.STARTING, parent).also { it.moving = moving; it.started = true }
        val first = gateway(entry)?.takeIf { entry.running && !it.running }
        status = (if (first != null) "Starting ${first.label} first: you'll join ${entry.label} once it's ready" else "Starting ${entry.label}: you'll join it once it's ready") to Theme.WARN
    }

    private fun send(command: String) {
        Minecraft.getInstance().player?.connection?.sendCommand(command.removePrefix("/"))
    }

    private fun done(text: String) {
        pending = null
        status = text to Theme.OK
    }

    private fun fail(text: String) {
        pending = null
        report(text, Theme.ERROR)
    }

    /** Sets [status]; in game away from the hub, says it in chat too. */
    private fun report(text: String, color: Int) {
        status = text to color
        val minecraft = Minecraft.getInstance()
        if (minecraft.player != null && minecraft.gui.screen() !is HubScreen) if (color == Theme.ERROR) Chat.error(text) else Chat.warn(text)
    }

    private fun verb(action: String) = when (action) {
        "start" -> "Starting"
        "stop" -> "Stopping"
        "restart" -> "Restarting"
        "rebuild" -> "Rebuilding"
        else -> action.replaceFirstChar { it.uppercase() }
    }

    /** The `error` of a JSON answer. */
    private fun errorOf(body: String?): String? =
        runCatching { JSON.parseToJsonElement(body.orEmpty()).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()?.takeIf { it.isNotBlank() }

    /** `host:port`, lower case, the default port written out: two ways of writing one address compare equal. */
    private fun normalize(address: String): String =
        runCatching { ServerAddress.parseString(address.trim()) }.getOrNull()?.let { "${it.host.lowercase().trimEnd('.')}:${it.port}" } ?: address.trim().lowercase()
}
