package games.qore.foreman.client.move

import games.qore.foreman.client.mcp.ClientMcp
import games.qore.foreman.client.mcp.ClientTool
import games.qore.foreman.client.mcp.InputTools
import games.qore.foreman.client.mcp.ToolFailure
import games.qore.foreman.client.util.arr
import games.qore.foreman.client.util.double
import games.qore.foreman.client.util.get
import games.qore.foreman.client.util.int
import games.qore.foreman.client.util.str
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.commands.arguments.EntityAnchorArgument
import net.minecraft.world.entity.Entity
import net.minecraft.world.phys.Vec3
import java.util.Locale

/**
 * `client_track`: the camera follows an entity where this client draws it, every tick, while keys are held or tapped,
 * as a perfect aimer would: for aim and hit-registration tests (does a shot at what the player sees land on the
 * server?), with client_lag for a far player. Steers through [InputTools], like client_wander, so it needs no frames.
 */
object TrackTool {
    private const val MAX_MS = 600_000

    fun init() {
        ClientMcp.register(ClientTool(
            "client_track",
            "Aims at an entity where this client draws it (its interpolated position), every tick for `ms`, holding `keys` " +
                "and pressing `tap` keys for one tick every `tap_every_ms`: a perfect aimer, for aim and hit-registration " +
                "tests (fire with key.use or key.attack; a shot then goes where the player saw the target). `entity`: a " +
                "player's name, an entity's custom name or UUID, or `nearest_player`. `part`: center (default), eyes or " +
                "feet. `lead_mps` aims ahead of a moving target by its motion over a projectile's flight time at that " +
                "speed (blocks a second; 0: none). Returns JSON: ticks, ticks it was seen, taps, the mean distance.",
            schema(
                "entity" to "string: a player name, a custom name, a UUID or nearest_player",
                "ms" to "integer: how long (max $MAX_MS)",
                "part" to "string: center (default), eyes or feet",
                "keys" to "array: key binding ids held meanwhile (key.use…)",
                "tap" to "array: key binding ids pressed one tick every tap_every_ms",
                "tap_every_ms" to "integer: default 350",
                "lead_mps" to "number: projectile speed to lead for, blocks a second (default 0)",
            ),
            enabled = { it.allowCommands },
            group = "Movement",
        ) { _, args -> listOf(ClientMcp.text(track(args))) })
    }

    private fun track(args: kotlinx.serialization.json.JsonObject): String {
        val target = args["entity"].str() ?: throw ToolFailure("entity: a player name, custom name, UUID or nearest_player")
        val ms = (args["ms"].int() ?: throw ToolFailure("ms: how long")).coerceIn(50, MAX_MS)
        val part = (args["part"].str() ?: "center").lowercase(Locale.ROOT)
        if (part !in setOf("center", "eyes", "feet")) throw ToolFailure("part: center, eyes or feet")
        val lead = (args["lead_mps"].double() ?: 0.0).coerceAtLeast(0.0)
        val every = InputTools.ticks(args["tap_every_ms"].int() ?: 350)
        val ticks = InputTools.ticks(ms)
        val held = keys(args["keys"].arr())
        val tapped = keys(args["tap"].arr())
        val state = State()
        val done = InputTools.drive(InputTools.Driver { player -> state.next(player, target, part, lead, ticks, every, held, tapped) })
        val stopped = InputTools.await(done, ticks)
        return buildJsonObject {
            stopped?.let { put("stopped", it) }
            put("ticks", state.tick)
            put("seen", state.seen)
            put("taps", state.taps)
            put("mean_distance", if (state.seen == 0) 0.0 else Math.round(state.distance / state.seen * 100) / 100.0)
            state.lastSeen?.let { put("target", it) }
        }.toString()
    }

    private fun keys(list: kotlinx.serialization.json.JsonArray?): Set<KeyMapping> = games.qore.foreman.client.mcp.ClientTools.onClient {
        list.orEmpty().map { InputTools.mapping(it.str() ?: throw ToolFailure("keys: binding ids")) }.toSet()
    }

    /** A track's ticks: client thread only */
    private class State {
        var tick = 0
        var seen = 0
        var taps = 0
        var distance = 0.0
        var lastSeen: String? = null
        private var previous: Vec3? = null

        fun next(player: LocalPlayer, target: String, part: String, lead: Double, ticks: Int, every: Int,
                 held: Set<KeyMapping>, tapped: Set<KeyMapping>): Set<KeyMapping>? {
            if (tick >= ticks) return null
            val entity = find(player, target)
            if (entity != null) {
                val at = when (part) {
                    "eyes" -> entity.eyePosition
                    "feet" -> entity.position()
                    else -> entity.boundingBox.center
                }
                val moved = previous?.let { entity.position().subtract(it) } ?: Vec3.ZERO
                previous = entity.position()
                val range = player.eyePosition.distanceTo(at)
                // ahead by its motion a tick × the ticks a projectile takes to get there
                val aim = if (lead > 0) at.add(moved.scale(range / lead * 20)) else at
                player.lookAt(EntityAnchorArgument.Anchor.EYES, aim)
                seen++
                distance += range
                lastSeen = entity.name.string
            } else {
                previous = null
            }
            val keys = if (tapped.isNotEmpty() && tick % every == 0) {
                taps++
                held + tapped
            } else held
            tick++
            return keys
        }

        private fun find(player: LocalPlayer, target: String): Entity? {
            val level = Minecraft.getInstance().level ?: return null
            val entities = level.entitiesForRendering().filter { it !== player && it.isAlive }
            if (target == "nearest_player") {
                return entities.filter { it is net.minecraft.world.entity.player.Player }.minByOrNull { it.distanceToSqr(player) }
            }
            return entities.firstOrNull { it.stringUUID == target || it.name.string == target || it.customName?.string == target }
        }
    }

    private fun schema(vararg props: Pair<String, String>) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            props.forEach { (name, spec) ->
                val type = spec.substringBefore(':')
                put(name, buildJsonObject {
                    put("type", type)
                    put("description", spec.substringAfter(':').trim())
                    if (type == "array") put("items", buildJsonObject { put("type", "string") })
                })
            }
        })
        put("required", kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("entity"))
            add(kotlinx.serialization.json.JsonPrimitive("ms"))
        })
    }
}
