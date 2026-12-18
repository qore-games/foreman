package games.qore.foreman.server.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.api.ForemanTool
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.api.ObjectKind
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.SchemaBuilder
import games.qore.foreman.server.mcp.Tool
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.mcp.ToolResult
import games.qore.foreman.server.mcp.schema
import games.qore.foreman.server.world.Box
import games.qore.foreman.server.world.Camera
import games.qore.foreman.server.world.Checks
import games.qore.foreman.server.world.Displays
import games.qore.foreman.server.world.Furniture
import games.qore.foreman.server.world.Grid
import games.qore.foreman.server.world.LevelChecks
import games.qore.foreman.server.world.ModelChecks
import games.qore.foreman.server.world.Reach
import games.qore.foreman.server.world.Scene
import games.qore.foreman.server.world.Renderer
import games.qore.foreman.server.world.Sync
import games.qore.foreman.server.world.Walk
import org.bukkit.World
import org.bukkit.util.BoundingBox
import org.joml.Vector3d
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The `survey` tool: every level design check over a whole map, tiled. The reachability sweep runs once over the whole
 * area (the [Walk] of each tile stitched into one [Reach.Graph]); the other checks run tile by tile with the sweep's
 * answer, keeping the findings of each tile's own columns; find_defects' kinds run over the whole box. Off the main
 * thread but for chunk snapshots and entity reads.
 */
object SurveyTools {
    private val DEFECTS = listOf("floating", "floating_leaves", "cut_trees", "trees_in_builds")
    val KINDS = listOf(
        "reach", "stairs", "obstruction", "embedded", "clutter", "surface", "facing", "collision", "overlaps", "furniture", "doors", "objects",
        "duplicates", "sunk", "floating_models", "walk",
    ) + DEFECTS
    private val DEFAULT = KINDS - "walk"
    private val SCENE = setOf("duplicates", "sunk", "floating_models")

    /** Columns surveyed at most, and blocks per column. */
    private const val MAX_COLUMNS = 1024L * 1024
    private const val MAX_HEIGHT = 384

    fun all(plugin: Foreman) = listOf(
        Tool(
            ForemanTool.SURVEY,
            "Level design QA of a whole area or map, tiled (up to 1024x1024 columns): runs every check a level designer " +
                "needs and returns a summary per kind and the worst findings of each, with coordinates, severity and a " +
                "one-line fix, optionally first-person snapshots of the worst. Kinds: reach (from `start`, default the " +
                "area's sides: walkable places nobody reaches with their size and how far above the nearest reached floor " +
                "they start, stairs or doors in them; traps players drop into and can't leave without a double jump), " +
                "stairs (stairs climbing into a wall, a ceiling or mid-air, a first step too high above the floor, steps " +
                "without headroom, ladders leading nowhere, platforms reached only by jumping a 1-block step), obstruction " +
                "(ways narrower than `width` because of furniture or a post: a signpost in a road; full collision cells " +
                "around thin parts), embedded (furniture models going into blocks, a collision cell walled into a wall or " +
                "a planter, floor furniture floating), clutter (the same furniture placed twice, pieces of one kind heaped " +
                "at random angles, seats with no room for legs), surface (top blocks wrong for their slope, `surface_rules` " +
                "or a natural preset), duplicates (the same display, text, furniture or ModelEngine model twice at one spot, " +
                "or one board twice side by side on a wall), sunk (displays and ModelEngine models going into blocks past a " +
                "decal's flush, frames or brackets framing nothing), floating_models (displays, furniture and ModelEngine " +
                "models nothing holds: no block nor piece under or touching them; `allow_floating` or the tag `floats` for " +
                "what flies), the check tool's facing, collision, overlaps, furniture, doors, objects and walk, " +
                "and find_defects' floating, floating_leaves, cut_trees, trees_in_builds. Run it over every area before " +
                "reporting a place done; fix, then run it again.",
            schema {
                vec("from", "A corner (or use area); its y at or under the ground", required = false)
                vec("to", "The opposite corner, above the tallest build", required = false)
                string("area", "A mark to survey instead of from/to", required = false)
                array("start", SchemaBuilder.vecSchema(), "Where players start (the spawn, an entrance): reach floods from there; default the outdoor spots on the area's sides", required = false)
                strings("kinds", "Subset of: ${KINDS.joinToString(", ")} (default all but walk)", required = false)
                int("width", "The narrowest way players need, in blocks (obstruction, default 2)", required = false)
                strings("allow_floating", "floating_models: what may fly, globs of what pieces show (an item model, `model <id>` for ModelEngine, a furniture id)", required = false)
                number("max_drop", "The highest drop players take on their way, in blocks (reach, default 3)", required = false)
                array(
                    "surface_rules", SchemaBuilder.type("object"),
                    "Surface rules: {slope: flat|gentle|steep|vertical|any, allow: [blocks], deny: [blocks], natural: true (natural ground only), label}; " +
                        "blocks as ids, globs (*_stairs) or tags (#leaves). Default: rock bared on flat tops among soil, grass blocks under a drop's top",
                    required = false,
                )
                int("tile", "Tile size in blocks, a multiple of 16 (default 128)", required = false)
                int("limit", "Worst findings listed per kind (default 10, max 200); the summary counts them all", required = false)
                int("snapshots", "First-person views of the worst findings, one per kind first (default 0, max 8)", required = false)
                enum("format", listOf("text", "json"), "json, for programs: {box, seconds, tiles, reach, summary: {<kind>: {errors, warnings}}, findings: {<kind>: [{at, severity, text, hint}]}, notes}", required = false)
                string("world", "World name", required = false)
            },
        ) { args -> survey(plugin, args) },
    )

    private fun survey(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val area = QualityTools.area(plugin, args)
        val box = Box(area.min.withY(max(world.minHeight, area.min.y())), area.max.withY(min(world.maxHeight - 1, area.max.y())))
        if (box.sizeX.toLong() * box.sizeZ > MAX_COLUMNS) throw ToolError("Area too large (${box.describe()}, max 1024x1024 columns): survey it in parts")
        if (box.sizeY > MAX_HEIGHT) throw ToolError("Area too tall (${box.sizeY} blocks, max $MAX_HEIGHT): give from at the ground and to over the tallest build")
        val kinds = args.strings("kinds").ifEmpty { DEFAULT }.toSet()
        kinds.firstOrNull { it !in KINDS }?.let { throw ToolError("Unknown kind '$it' (${KINDS.joinToString(", ")})") }
        val tile = (args.int("tile", 128) / 16 * 16).coerceIn(32, 256)
        val limit = args.int("limit", 10).coerceIn(1, 200)
        val width = args.int("width", 2).coerceIn(1, 6)
        val maxDrop = args.double("max_drop", 3.0).coerceIn(0.0, 32.0)
        val rules = if (args.has("surface_rules")) Sync.main { LevelChecks.rules(args.array("surface_rules").map { it.asJsonObject }) } else null
        val started = System.nanoTime()
        val notes = ArrayList<String>()
        val issues = ArrayList<Checks.Issue>()

        val tiles = ArrayList<Box>()
        for (x in box.min.x()..box.max.x() step tile) for (z in box.min.z()..box.max.z() step tile) {
            tiles += Box(BlockVector3.at(x, box.min.y(), z), BlockVector3.at(min(x + tile - 1, box.max.x()), box.max.y(), min(z + tile - 1, box.max.z())))
        }

        // The whole area's walkable spots, tile by tile, flooded once.
        var reachText = ""
        val sweep = if (kinds.any { it in setOf("reach", "stairs", "obstruction", "walk") }) {
            val graph = Reach.Graph()
            for (t in tiles) {
                val read = t.grow(1, 0, 1)
                Furniture.ensureLoaded(world, read)
                val furniture = Sync.main { Furniture.inBox(world, read) }
                val grid = Grid.read(world, read)
                grid.doorways = Furniture.doorways(furniture)
                val walk = Walk(grid, Furniture.props(furniture))
                Reach.add(graph, walk, { x, z -> x in t.min.x()..t.max.x() && z in t.min.z()..t.max.z() }, LevelChecks.flags(grid, walk, LevelChecks.used(furniture)))
            }
            graph.finish()
            val starts = if (args.has("start")) args.array("start").map { Args.vecOf(it) } else emptyList()
            val seeds = if (starts.isNotEmpty()) starts.mapNotNull { graph.nearest(it.x(), it.y(), it.z()) } else Reach.border(graph, box.min.x(), box.min.z(), box.max.x(), box.max.z())
            if (seeds.isEmpty()) throw ToolError(if (starts.isNotEmpty()) "No walkable spot within 4 blocks of the start" else "No outdoor walkable spot on the area's sides: give `start`")
            val result = Reach.sweep(graph, seeds, maxDrop)
            val counts = Reach.Counts()
            issues += Reach.issues(result, counts = counts).filter { it.check in kinds }
            val reached = result.reached.count { it }
            reachText = "Reach from ${if (starts.isNotEmpty()) starts.joinToString(" ") { Box.fmt(it) } else "${seeds.size} spots on the area's sides"}: " +
                "$reached of ${graph.size} walkable spots reached (${reached * 100 / max(1, graph.size)}%); " +
                "${result.unreachable.size} unreachable places (largest ${Reach.largest(result.unreachable)} spots, ${counts.tops} of them roofs, wall tops or canopies nobody needs: ${counts.topSpots} spots), " +
                "${result.traps.size} traps (largest ${Reach.largest(result.traps)} spots, ${Reach.spots(result.traps)} in all)."
            result
        } else null
        val reachedAt = sweep?.let { r -> { x: Int, y: Int, z: Int -> r.graph.find(x, y, z)?.let { r.reached[it] } ?: false } }
        val backAt = sweep?.let { r -> { x: Int, y: Int, z: Int -> r.graph.find(x, y, z)?.let { r.back[it] } ?: false } }

        // The other checks, tile by tile with a margin around (neighbours, furniture across the edge).
        val local = kinds.filter { it in Checks.ALL && it != "reach" }.toSet()
        if (local.isNotEmpty()) for (t in tiles) {
            val read = t.grow(6, 0, 6)
            Furniture.ensureLoaded(world, read)
            val (furniture, entries) = Sync.main { Furniture.inBox(world, read) to Displays.read(world, read) }
            val extras = if (local.any { it in SCENE }) Sync.main { Scene.extras(world, read) } else Scene.Extras.NONE
            val grid = Grid.read(world, read)
            val objects = if ("objects" in local || "overlaps" in local || local.any { it in SCENE }) Sync.main {
                plugin.worlds.objects.find(world, BoundingBox(read.min.x().toDouble(), read.min.y().toDouble(), read.min.z().toDouble(), read.max.x() + 1.0, read.max.y() + 1.0, read.max.z() + 1.0))
            }.objects else emptyList()
            val lines = objects.filter { it.kind.shape == ObjectKind.Shape.LINE }.map { o -> ModelChecks.Line(o.kind.label, o.obj.id, o.line.map { Vector3d(it.x, it.y, it.z) }) }
            val objectDisplays = objects.mapNotNull { runCatching { UUID.fromString(it.obj.id) }.getOrNull() }.toSet()
            val options = Checks.Options(
                width = width, surfaceRules = rules, maxDrop = maxDrop, reached = reachedAt, back = backAt, core = t,
                claims = plugin.worlds.reserved(world.name), allowFloating = args.strings("allow_floating"),
            )
            issues += Checks.run(grid, furniture, Displays.bake(entries), local, options, lines, objectDisplays, extras).issues
        }
        val defects = kinds.filter { it in DEFECTS }.toSet()
        if (defects.isNotEmpty()) {
            val found = DefectTools.issues(plugin, world, box, defects)
            if (found == null) notes += "floating, cut_trees and the other find_defects kinds were skipped: most blocks of the box are held by nothing, its bottom (y=${box.min.y()}) must be at or under the ground."
            else issues += found
        }
        // What tiles counted apart (a definition's thin cells), as one finding.
        val merged = issues.filter { it.key == null } + issues.filter { it.key != null }.groupBy { it.check to it.key }.values.map { same ->
            val first = same.first()
            val total = same.sumOf { it.weight }
            Checks.Issue(first.check, first.severity, first.x, first.y, first.z, first.text.replaceFirst(Regex("^\\d+"), total.toInt().toString()), first.hint, total, first.key)
        }
        issues.clear()
        issues += merged
        plugin.bridge?.onCheck(world, box, issues)

        val byKind = KINDS.filter { it in kinds }.associateWith { k ->
            issues.filter { it.check == k }.sortedWith(compareBy<Checks.Issue> { it.severity }.thenByDescending { it.weight })
        }
        val seconds = (System.nanoTime() - started) / 1e9
        // Before the snapshots: json carries none, and each one renders the world around a finding.
        if (args.string("format", "text") == "json") return ToolResult.text(json(box, seconds, tiles.size, reachText, byKind, limit, notes).toString())
        val snapshots = snapshots(world, byKind, args.int("snapshots", 0).coerceIn(0, 8), sweep)

        val out = StringBuilder()
        val errors = issues.count { it.severity == Checks.Severity.ERROR }
        out.appendLine("Survey of ${box.describe()} in ${tiles.size} tile(s) of $tile, ${"%.1f".format(seconds)} s: $errors error(s), ${issues.size - errors} warning(s).")
        if (reachText.isNotEmpty()) out.appendLine(reachText)
        out.appendLine("Summary: " + byKind.entries.joinToString("; ") { (k, l) ->
            val e = l.count { it.severity == Checks.Severity.ERROR }
            "$k ${if (l.isEmpty()) "0" else "$e error(s), ${l.size - e} warning(s)"}"
        } + ".")
        notes.forEach { out.appendLine(it) }
        for ((kind, list) in byKind) {
            if (list.isEmpty()) continue
            out.appendLine()
            out.appendLine("$kind (${list.size}${if (list.size > limit) ", the $limit worst" else ""}):")
            list.take(limit).forEachIndexed { i, issue ->
                out.appendLine("${i + 1}. ${if (issue.severity == Checks.Severity.ERROR) "ERROR" else "warn"} ${issue.at()}: ${issue.text}" + (issue.hint?.let { " -> fix: $it" } ?: ""))
            }
        }
        if (issues.isEmpty()) out.appendLine("No issue found.")
        if (snapshots.isEmpty()) return ToolResult.text(out.toString())
        out.appendLine().appendLine("Snapshots: " + snapshots.joinToString("; ") { it.first })
        return ToolResult.images(out.toString(), snapshots.map { it.second })
    }

    /** First-person views of the [count] worst findings, the worst of each kind first, from a reached spot near each. */
    private fun snapshots(world: World, byKind: Map<String, List<Checks.Issue>>, count: Int, sweep: Reach.Result?): List<Pair<String, ByteArray>> {
        if (count == 0) return emptyList()
        val picked = ArrayList<Checks.Issue>()
        var round = 0
        while (picked.size < count && byKind.values.any { it.size > round }) {
            byKind.values.mapNotNull { it.getOrNull(round) }.sortedBy { it.severity }.forEach { if (picked.size < count) picked += it }
            round++
        }
        return picked.mapIndexed { i, issue ->
            val target = Vector3d(issue.x + 0.5, issue.y + 0.5, issue.z + 0.5)
            val eye = eye(world, issue, sweep) ?: Vector3d(issue.x + 3.5, issue.y + 3.0, issue.z + 3.5)
            val (yaw, pitch) = Camera.lookAt(eye, target)
            val view = Camera.View(eye, yaw, pitch, 70.0)
            val caption = "#${i + 1} ${issue.check} ${issue.at()}"
            val stage = Camera.world(world, listOf(view), 40, "day")
            "$caption seen from [%.1f, %.1f, %.1f]".format(eye.x, eye.y, eye.z) to Renderer.png(stage.render(view, 640, 360, 40.0, caption))
        }
    }

    /**
     * An eye a little over standing height on a reached spot 3 to 7 blocks from [issue], the closest to 4.5 that sees it
     * (no opaque full block on the line between).
     */
    private fun eye(world: World, issue: Checks.Issue, sweep: Reach.Result?): Vector3d? {
        val r = sweep ?: return null
        val g = r.graph
        val candidates = ArrayList<Pair<Double, Vector3d>>()
        for (dx in -7..7) for (dz in -7..7) {
            val d = Math.hypot(dx.toDouble(), dz.toDouble())
            if (d < 3 || d > 7) continue
            for (n in g.column(issue.x + dx, issue.z + dz)) {
                if (!r.reached[n] || abs(g.y(n) - issue.y) > 4) continue
                candidates += (abs(d - 4.5) + abs(g.y(n) - issue.y) * 0.5) to Vector3d(g.x(n) + 0.5, g.floor(n) + 2.2, g.z(n) + 0.5)
            }
        }
        val target = Vector3d(issue.x + 0.5, issue.y + 0.5, issue.z + 0.5)
        return Sync.main {
            candidates.sortedBy { it.first }.take(40).map { it.second }.firstOrNull { e ->
                val steps = (e.distance(target) / 0.25).toInt()
                (1 until steps - 2).none { i ->
                    val p = Vector3d(e).lerp(target, i.toDouble() / steps)
                    world.getBlockAt(kotlin.math.floor(p.x).toInt(), kotlin.math.floor(p.y).toInt(), kotlin.math.floor(p.z).toInt()).type.isOccluding
                }
            } ?: candidates.minByOrNull { it.first }?.second
        }
    }

    private fun json(box: Box, seconds: Double, tiles: Int, reach: String, byKind: Map<String, List<Checks.Issue>>, limit: Int, notes: List<String>) = JsonObject().apply {
        add("box", JsonArray().apply { listOf(box.min.x(), box.min.y(), box.min.z(), box.max.x(), box.max.y(), box.max.z()).forEach { add(it) } })
        addProperty("seconds", Math.round(seconds * 10) / 10.0)
        addProperty("tiles", tiles)
        if (reach.isNotEmpty()) addProperty("reach", reach)
        add("summary", JsonObject().apply {
            byKind.forEach { (k, l) ->
                add(k, JsonObject().apply {
                    addProperty("errors", l.count { it.severity == Checks.Severity.ERROR })
                    addProperty("warnings", l.count { it.severity == Checks.Severity.WARNING })
                })
            }
        })
        add("findings", JsonObject().apply {
            byKind.forEach { (k, l) ->
                add(k, JsonArray().apply {
                    l.take(limit).forEach { i ->
                        add(JsonObject().apply {
                            add("at", JsonArray().apply { add(i.x); add(i.y); add(i.z) })
                            addProperty("severity", i.severity.name.lowercase())
                            addProperty("text", i.text)
                            i.hint?.let { addProperty("hint", it) }
                        })
                    }
                })
            }
        })
        add("notes", JsonArray().apply { notes.forEach { add(it) } })
    }
}
