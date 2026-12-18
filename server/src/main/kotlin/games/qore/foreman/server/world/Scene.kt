package games.qore.foreman.server.world

import games.qore.foreman.server.integrations.ModelEngineScene
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.TextDisplay
import org.bukkit.util.BoundingBox
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import java.util.UUID
import kotlin.math.max

/**
 * Everything that shows in a place besides its blocks, as the boxes of its models: item and block displays, the
 * furniture drawn with them, text displays (their text's plane) and ModelEngine models (their bones' item models where
 * the plugin puts them). What the sight, duplicate, sunk and floating checks look at.
 */
object Scene {
    enum class Kind { DISPLAY, FURNITURE, TEXT, MODEL }

    /**
     * One thing shown: [what] it shows (an item model, a block, a furniture id, a text, a ModelEngine model: equal for
     * two copies of one thing), [label] how a finding names it, [tags] its entity's scoreboard tags.
     */
    class Piece(
        val key: String, val kind: Kind, val what: String, val label: String, val solids: List<Solid>,
        val tags: Set<String> = emptySet(), val saved: Boolean = true,
    ) {
        val min: Vector3d = solids.fold(Vector3d(Double.MAX_VALUE)) { a, s -> a.min(s.min) }
        val max: Vector3d = solids.fold(Vector3d(-Double.MAX_VALUE)) { a, s -> a.max(s.max) }
        val center: Vector3d get() = Vector3d(min).add(max).mul(0.5)
        val size: Vector3d get() = Vector3d(max).sub(min)
        fun at() = "[%.1f, %.1f, %.1f]".format(center.x, center.y, center.z)
    }

    /** What the displays read can't say: text displays and the scoreboard tags of displays, read on the main thread. */
    class Extras(val texts: List<Piece>, val tags: Map<UUID, Set<String>>, val models: List<Piece>) {
        companion object {
            val NONE = Extras(emptyList(), emptyMap(), emptyList())
        }
    }

    /** Text displays, display tags and ModelEngine models in [box] (and 4 blocks around). Main thread. */
    fun extras(world: World, box: Box): Extras {
        val bounds = BoundingBox(box.min.x() - 4.0, box.min.y() - 4.0, box.min.z() - 4.0, box.max.x() + 5.0, box.max.y() + 5.0, box.max.z() + 5.0)
        val texts = ArrayList<Piece>()
        val tags = HashMap<UUID, Set<String>>()
        for (e in world.getNearbyEntities(bounds) { it is Display }) {
            val d = e as Display
            if (d.scoreboardTags.isNotEmpty()) tags[d.uniqueId] = d.scoreboardTags.toSet()
            if (d is TextDisplay) text(d)?.let { texts += it }
        }
        val models = if (Bukkit.getPluginManager().isPluginEnabled("ModelEngine")) {
            runCatching { ModelEngineScene.pieces(world, bounds) }.getOrElse { emptyList() }
        } else emptyList()
        return Extras(texts, tags, models)
    }

    /**
     * A text display's text as the plane it is drawn on: 40 text pixels to the block, a character about 6 wide and a
     * line 10 high, centred on the entity and rising from it. Billboarded text turns with the viewer: its plane is
     * the one it shows to someone looking north.
     */
    private fun text(d: TextDisplay): Piece? {
        val plain = PlainTextComponentSerializer.plainText().serialize(d.text()).trim()
        if (plain.isEmpty()) return null
        val lines = plain.split('\n')
        val widthPx = (d.lineWidth.takeIf { it > 0 } ?: 200).coerceAtMost(lines.maxOf { it.length } * 6)
        val wrapped = lines.sumOf { l -> max(1, (l.length * 6 + d.lineWidth - 1) / max(1, d.lineWidth)) }
        val w = max(6, widthPx) / 40.0
        val h = wrapped * 10 / 40.0
        val l = d.location
        val t = d.transformation
        val pose = Matrix4d().translate(l.x, l.y, l.z)
            .rotate(Quaterniond().rotationYXZ(-Math.toRadians(l.yaw.toDouble()), Math.toRadians(l.pitch.toDouble()), 0.0))
            .translate(t.translation.x.toDouble(), t.translation.y.toDouble(), t.translation.z.toDouble())
            .rotate(Quaterniond(t.leftRotation.x.toDouble(), t.leftRotation.y.toDouble(), t.leftRotation.z.toDouble(), t.leftRotation.w.toDouble()))
            .scale(t.scale.x.toDouble(), t.scale.y.toDouble(), t.scale.z.toDouble())
            .rotate(Quaterniond(t.rightRotation.x.toDouble(), t.rightRotation.y.toDouble(), t.rightRotation.z.toDouble(), t.rightRotation.w.toDouble()))
        val plane = Solid.box(-w / 2, 0.0, 0.0, w / 2, h, 0.0).transformed(pose)
        val short = if (plain.length > 40) plain.take(38).replace('\n', ' ') + "…" else plain.replace('\n', ' ')
        return Piece(d.uniqueId.toString(), Kind.TEXT, "text \"$short\"", "text \"$short\"", listOf(plane), d.scoreboardTags.toSet(), d.isPersistent)
    }

    /**
     * Every piece of the place: [shown] displays (the [furniture]'s labelled with its id; [skip]: world objects drawn
     * with displays, such as cables, kept as unsaved pieces: they hold and hide things but aren't checked) and the
     * [extras]. Off the main thread.
     */
    fun pieces(shown: List<Displays.Shown>, furniture: List<Furniture.Placed>, extras: Extras, skip: Set<UUID> = emptySet()): List<Piece> {
        val roots = furniture.filter { it.entity != null }.associateBy { it.entity!! }
        val out = ArrayList<Piece>()
        for (d in shown) {
            if (d.baked.solids.isEmpty()) continue
            val f = roots[d.id]
            val saved = d.saved && d.id !in skip
            val what = d.what.removePrefix("minecraft:")
            out += if (f != null) Piece(d.id.toString(), Kind.FURNITURE, f.id, "${f.id} [${f.x}, ${f.y}, ${f.z}]", d.baked.solids, extras.tags[d.id].orEmpty(), saved)
            else {
                val c = Vector3d(d.baked.min).add(d.baked.max).mul(0.5)
                Piece(d.id.toString(), Kind.DISPLAY, what, "display $what at [%.1f, %.1f, %.1f]".format(c.x, c.y, c.z), d.baked.solids, extras.tags[d.id].orEmpty(), saved)
            }
        }
        return out + extras.texts + extras.models
    }

    /** Whether [what] matches one of [globs] (`*` any run of characters, a bare word anywhere in it). */
    fun matches(what: String, globs: List<String>): Boolean = globs.any { g ->
        if ('*' !in g) g in what else Regex(g.split('*').joinToString(".*") { Regex.escape(it) }).matches(what)
    }
}
