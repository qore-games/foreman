package games.qore.foreman.server.tools

import com.google.gson.JsonObject
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.SchemaBuilder
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.world.Box
import games.qore.foreman.server.world.Checks
import games.qore.foreman.server.world.Displays
import games.qore.foreman.server.world.Furniture
import games.qore.foreman.server.world.Grid
import games.qore.foreman.server.world.Scene
import games.qore.foreman.server.world.SceneChecks
import games.qore.foreman.server.world.Sight
import games.qore.foreman.server.world.Sync
import org.bukkit.World
import org.bukkit.util.BoundingBox
import org.joml.Vector3d
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** The check tool's viewpoint checks (occlusion, spacing): their arguments, the area they read, their run. */
object SightCheck {
    private const val MAX_VOLUME = 6_000_000L

    fun schema(s: SchemaBuilder) = with(s) {
        array(
            "views", SchemaBuilder.type("object"),
            "occlusion and spacing: viewpoints {eye: [x, y, z] (feet + 1.62), yaw (Minecraft yaw it faces, 180 = north; optional), fov (horizontal, default 110), label}: an arrival point, a landmark's approach",
            required = false,
        )
        array(
            "heroes", SchemaBuilder.type("object"),
            "occlusion: what must be seen from the views: {label, from: [x, y, z], to: [x, y, z], outline?: [[x, z], …]} (everything in the box, or in the polygon) or {label, model: glob of what a piece shows (an item model, " +
                "`model <id>` for a ModelEngine model, a furniture id), near: [x, y, z], radius (default 8)}",
            required = false,
        )
        array(
            "groups", SchemaBuilder.type("object"),
            "spacing: groups seen side by side from the views (the cells along a wall): {label, from: [x, y, z], to: [x, y, z], outline: [[x, z], …] (optional: a polygon within the box, for a cell on a diagonal wall)}; what the eye sees of them above the viewer's floor counts",
            required = false,
        )
        strings("ignore", "spacing: what is the plain wall between the groups, never part of one (globs of block ids or what pieces show: `gray_concrete`, `*_terracotta`)", required = false)
        number("above", "spacing: blocks count from this y up (default the first view's feet + 0.25: the floor left out)", required = false)
    }

    private fun point(o: JsonObject, name: String): Vector3d? = o.getAsJsonArray(name)?.let {
        if (it.size() != 3) throw ToolError("$name: expected [x, y, z], got $it")
        Vector3d(it[0].asDouble, it[1].asDouble, it[2].asDouble)
    }

    private fun box(o: JsonObject, what: String): Pair<Vector3d, Vector3d> {
        val a = point(o, "from") ?: throw ToolError("$what: give from and to")
        val b = point(o, "to") ?: throw ToolError("$what: give from and to")
        // Block corners, both included.
        return Vector3d(a).min(b).floor() to Vector3d(a).max(b).floor().add(1.0, 1.0, 1.0)
    }

    /** An `outline` polygon [[x, z], …] of three corners or more. */
    private fun outline(o: JsonObject): List<DoubleArray>? =
        o.getAsJsonArray("outline")?.map { p -> p.asJsonArray.let { doubleArrayOf(it[0].asDouble, it[1].asDouble) } }?.takeIf { it.size >= 3 }

    /** Runs the [kinds] of [Checks.SIGHT] asked; [base]: the check's own area, read too when given. */
    fun run(plugin: Foreman, world: World, args: Args, kinds: Set<String>, base: Box?): Pair<List<Checks.Issue>, List<String>> {
        if (!args.has("views")) throw ToolError("occlusion and spacing need views: [{eye: [x, y, z], yaw?, label?}]")
        val views = args.array("views").mapIndexed { i, e ->
            val o = e.asJsonObject
            Sight.View(o.get("label")?.asString ?: "view ${i + 1}", point(o, "eye") ?: throw ToolError("views[$i]: give eye"),
                o.get("yaw")?.asDouble, o.get("fov")?.asDouble ?: 110.0)
        }
        val heroes = if ("occlusion" in kinds && args.has("heroes")) args.array("heroes").map { it.asJsonObject } else emptyList()
        val groups = if ("spacing" in kinds && args.has("groups")) args.array("groups").mapIndexed { i, e ->
            val o = e.asJsonObject
            val (lo, hi) = box(o, "groups[$i]")
            Sight.Group(o.get("label")?.asString ?: "group ${i + 1}", lo, hi, outline(o))
        } else emptyList()
        if ("occlusion" in kinds && heroes.isEmpty() && "spacing" !in kinds) throw ToolError("occlusion needs heroes")
        if ("spacing" in kinds && groups.size < 2 && "occlusion" !in kinds) throw ToolError("spacing needs two groups or more")

        // The area read: the eyes, the heroes and the groups (and the check's own area).
        val lo = Vector3d(Double.MAX_VALUE)
        val hi = Vector3d(-Double.MAX_VALUE)
        fun add(p: Vector3d, r: Double = 0.0) { lo.min(Vector3d(p).sub(r, r, r)); hi.max(Vector3d(p).add(r, r, r)) }
        views.forEach { add(it.eye, 2.0) }
        groups.forEach { add(it.lo); add(it.hi) }
        heroes.forEach { o -> point(o, "from")?.let(::add); point(o, "to")?.let(::add); point(o, "near")?.let { add(it, o.get("radius")?.asDouble ?: 8.0) } }
        base?.let { add(Vector3d(it.min.x().toDouble(), it.min.y().toDouble(), it.min.z().toDouble())); add(Vector3d(it.max.x() + 1.0, it.max.y() + 1.0, it.max.z() + 1.0)) }
        val area = Box(
            BlockVector3.at(floor(lo.x).toInt() - 2, max(world.minHeight, floor(lo.y).toInt() - 2), floor(lo.z).toInt() - 2),
            BlockVector3.at(ceil(hi.x).toInt() + 2, min(world.maxHeight - 1, ceil(hi.y).toInt() + 2), ceil(hi.z).toInt() + 2),
        )
        if (area.volume > MAX_VOLUME) throw ToolError("The views, heroes and groups span ${area.describe()}, too much to read (max $MAX_VOLUME blocks): check fewer at once")

        Furniture.ensureLoaded(world, area)
        val (furniture, entries) = Sync.main { Furniture.inBox(world, area) to Displays.read(world, area) }
        val extras = Sync.main { Scene.extras(world, area) }
        val objects = Sync.main {
            plugin.worlds.objects.find(world, BoundingBox(area.min.x().toDouble(), area.min.y().toDouble(), area.min.z().toDouble(), area.max.x() + 1.0, area.max.y() + 1.0, area.max.z() + 1.0))
        }.objects
        val skip = objects.mapNotNull { runCatching { UUID.fromString(it.obj.id) }.getOrNull() }.toSet()
        val grid = Grid.read(world, area)
        val pieces = Scene.pieces(Displays.bake(entries), furniture, extras, skip)
        val issues = ArrayList<Checks.Issue>()
        val notes = ArrayList<String>()
        notes += "Views read ${area.describe()}: ${pieces.size} pieces (${extras.models.size} ModelEngine models, ${extras.texts.size} texts)."
        val caster by lazy { Sight.Caster(grid, SceneChecks.Index(pieces)) }
        if ("occlusion" in kinds && heroes.isNotEmpty()) {
            val targets = heroes.mapIndexed { i, o ->
                val label = o.get("label")?.asString ?: "hero ${i + 1}"
                val glob = o.get("model")?.asString
                if (glob == null) box(o, "heroes[$i]").let { (a, b) -> Sight.Target(label, a, b, emptyList(), outline(o)?.let { Sight.Group(label, a, b, it) }) }
                else {
                    val near = point(o, "near")
                    val r = o.get("radius")?.asDouble ?: 8.0
                    Sight.Target(label, null, null, pieces.filter { p -> Scene.matches(p.what, listOf(glob)) && (near == null || p.center.distance(near) <= r) })
                }
            }
            Sight.occlusion(caster, views, targets, issues, notes)
        }
        if ("spacing" in kinds && groups.size >= 2) {
            val above = if (args.has("above")) args.double("above", 0.0) else null
            Sight.spacing(caster, views, groups, above, issues, notes, args.strings("ignore"))
        }
        return issues to notes
    }
}
