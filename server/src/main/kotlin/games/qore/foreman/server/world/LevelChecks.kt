package games.qore.foreman.server.world

import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Tag
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Directional
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Stairs
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The level design checks read from a [Grid], its [Walk] and its furniture: the plain checks ([Reach], [StairChecks],
 * [Passages], [Clutter], [Surfaces]) given what they need of the world.
 */
object LevelChecks {
    /** The [Reach] flags of [walk]'s spots: what they stand on, over them and next to them. */
    fun flags(grid: Grid, walk: Walk, used: Set<Long>): (Walk.Node) -> Int {
        val surface = HashMap<Long, Int>()
        return { node ->
            val k = (node.x.toLong() shl 32) or (node.z.toLong() and 0xffffffffL)
            val top = surface.getOrPut(k) { (grid.box.max.y() downTo grid.box.min.y()).firstOrNull { y -> Blocks.isNaturalGround(grid.type(node.x, y, node.z)) } ?: Int.MIN_VALUE }
            var f = 0
            if (node.covered) f = f or Reach.COVERED
            if (Blocks.isNaturalGround(node.on)) f = f or Reach.NATURAL
            if (Tag.LEAVES.isTagged(node.on)) f = f or Reach.LEAVES
            if (node.stairs != null) f = f or Reach.STAIRS
            // Ladders and scaffolding are put there for players; vines grow.
            if (node.kind == Walk.Kind.CLIMB && grid.type(node.x, node.y, node.z).let { it == Material.LADDER || it == Material.SCAFFOLDING }) f = f or Reach.CLIMB
            if (node.kind == Walk.Kind.WATER) f = f or Reach.WATER
            if (node.y < top && Blocks.isNaturalGround(node.on)) f = f or Reach.BURIED
            val near = (-1..1).any { dx -> (-1..1).any { dz -> (0..1).any { dy ->
                val x = node.x + dx; val y = node.y + dy; val z = node.z + dz
                Checks.cellKey(x, y, z) in used || grid.data(x, y, z).let { it is Door || Grid.isContainer(it.material) }
            } } }
            if (near) f = f or Reach.USED
            f
        }
    }

    /** The cells (and roots) of the furniture players use: seats, containers, anything with a behaviour. */
    fun used(furniture: List<Furniture.Placed>): Set<Long> = furniture.filter { it.interactive || it.seat }
        .flatMap { f -> f.cells.map { Checks.cellKey(it.x(), it.y(), it.z()) } + Checks.cellKey(f.x, f.y, f.z) }.toSet()

    /** [walk] as a [Reach.Graph] of its own. */
    fun graph(grid: Grid, walk: Walk, furniture: List<Furniture.Placed>): Reach.Graph {
        val g = Reach.Graph()
        Reach.add(g, walk, { _, _ -> true }, flags(grid, walk, used(furniture)))
        return g.finish()
    }

    // ---- Stairs -----------------------------------------------------------------------------------------------------

    fun stairs(grid: Grid, walk: Walk, reached: (Int, Int, Int) -> Boolean, issues: MutableList<Issue>) {
        val b = grid.box
        val list = ArrayList<StairChecks.Stair>()
        val ladders = ArrayList<StairChecks.Ladder>()
        for (x in b.min.x()..b.max.x()) for (z in b.min.z()..b.max.z()) {
            var ladderFrom = Int.MIN_VALUE
            var ladderFacing: org.bukkit.block.BlockFace? = null
            for (y in b.min.y()..b.max.y()) {
                val d = grid.data(x, y, z)
                if (d is Stairs && d.half == Bisected.Half.BOTTOM && d.facing.modY == 0) list += StairChecks.Stair(x, y, z, d.facing.modX, d.facing.modZ)
                val ladder = d.material == Material.LADDER
                if (ladder && ladderFrom == Int.MIN_VALUE) { ladderFrom = y; ladderFacing = (d as? Directional)?.facing }
                if (!ladder && ladderFrom != Int.MIN_VALUE) {
                    ladderFacing?.let { if (y - ladderFrom >= 2) ladders += StairChecks.Ladder(x, z, ladderFrom, y - 1, it.modX, it.modZ) }
                    ladderFrom = Int.MIN_VALUE
                }
            }
        }
        if (list.isEmpty() && ladders.isEmpty()) return
        val site = object : StairChecks.Site {
            override fun spots(x: Int, z: Int) = walk.column(x, z).map { walk.nodes[it] }.map { StairChecks.Spot(it.y, it.floor, reached(it.x, it.y, it.z)) }
            override fun wall(x: Int, y: Int, z: Int) = grid.solid(x, y, z).let { !it.empty && it.top - it.bottom >= 0.75 }
            override fun support(x: Int, y: Int, z: Int) = grid.solid(x, y - 1, z).top >= 0.5
        }
        for (f in StairChecks.check(site, list, ladders)) {
            issues += Issue("stairs", if (f.error) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z, f.text, f.hint, f.weight)
        }
    }

    // ---- Obstruction ------------------------------------------------------------------------------------------------

    fun obstruction(
        grid: Grid, walk: Walk, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, reached: (Int, Int, Int) -> Boolean,
        width: Int, issues: MutableList<Issue>,
    ) {
        val n = walk.nodes
        val ok = BooleanArray(n.size) { n[it].kind == Walk.Kind.GROUND && reached(n[it].x, n[it].y, n[it].z) }
        // The paving (built floors, paths, gravel): a road's own width, its grass verges aside.
        fun pavedBlock(m: Material) = !Blocks.isNaturalGround(m) || Checks.DEFAULT_ROADS(m)
        val paved = BooleanArray(n.size) { ok[it] && pavedBlock(n[it].on) }
        val owner = HashMap<Long, Furniture.Placed>()
        furniture.forEach { f -> f.cells.forEach { owner[Checks.cellKey(it.x(), it.y(), it.z())] = f } }
        // A step of 0.6, up a stairs step, or down a step of 1.
        fun level(on: BooleanArray, x: Int, z: Int, floor: Double): Double? = walk.column(x, z).filter { i ->
            val d = n[i].floor - floor
            on[i] && (abs(d) <= 0.6 || (d <= 1.05 && (d < 0 || n[i].stairs != null) && d >= -1.05))
        }.minByOrNull { abs(n[it].floor - floor) }?.let { n[it].floor }
        fun solidBlock(x: Int, y: Int, z: Int) = Checks.cellKey(x, y, z) !in owner && !grid.solid(x, y, z).empty
        fun post(x: Int, y: Int, z: Int) = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).none { (dx, dz) -> solidBlock(x + dx, y, z + dz) } && !grid.solid(x, y + 2, z).full
        // An obstacle: where it is, how to name it, how many columns it takes, and whether it is furniture.
        class Obstacle(val x: Int, val y: Int, val z: Int, val label: String, val columns: Int, val furniture: Boolean)
        val labels = HashMap<String, Obstacle>()
        fun site(on: BooleanArray, road: Boolean) = object : Passages.Site {
            override fun level(x: Int, z: Int, floor: Double) = level(on, x, z, floor)
            override fun obstacle(x: Int, z: Int, floor: Double): String? {
                val y = floor(floor + 0.01).toInt()
                if (!grid.inside(x, y, z) || grid.solid(x, y - 1, z).top < 0.5 || (road && !pavedBlock(grid.type(x, y - 1, z)))) return null
                var found: String? = null
                for (yy in y..y + 1) {
                    val f = owner[Checks.cellKey(x, yy, z)]
                    when {
                        f != null -> {
                            val id = "f:${f.handle ?: f.entity ?: "${f.x},${f.y},${f.z}"}"
                            labels.putIfAbsent(id, Obstacle(f.x, f.y, f.z, "${f.id} at [${f.x}, ${f.y}, ${f.z}]", f.cells.map { it.x() to it.z() }.distinct().size, true))
                            if (found == null) found = id
                        }
                        grid.solid(x, yy, z).empty -> {}
                        post(x, y, z) -> {
                            val id = "b:$x,$y,$z"
                            labels.putIfAbsent(id, Obstacle(x, yy, z, "${Blocks.id(grid.type(x, yy, z))} at [$x, $yy, $z]", 1, false))
                            if (found == null) found = id
                        }
                        else -> return null
                    }
                }
                return found
            }
        }
        fun spots(on: BooleanArray) = n.indices.filter { on[it] }.map { Triple(n[it].x, n[it].z, n[it].floor) }
        val byObstacle = LinkedHashMap<String, MutableList<Passages.Pinch>>()
        val onRoad = HashSet<String>()
        Passages.pinches(site(ok, false), spots(ok), width).forEach { p -> p.obstacles.forEach { byObstacle.getOrPut(it) { ArrayList() } += p } }
        Passages.pinches(site(paved, true), spots(paved), width).forEach { p -> p.obstacles.forEach { onRoad += it; byObstacle.getOrPut(it) { ArrayList() } += p } }
        for ((id, list) in byObstacle) {
            val obstacle = labels[id] ?: continue
            val label = obstacle.label
            val columns = obstacle.columns
            val worst = list.minBy { it.actual }
            val outdoors = list.any { p -> walk.column(p.x, p.z).any { !n[it].covered && abs(n[it].floor - p.floor) < 0.1 } }
            val small = columns <= 2
            val post = columns == 1
            issues += Issue(
                // On the paving, a post in the way or a 1-block squeeze outdoors; anywhere else (terrain, a garden) a warning.
                "obstruction", if (id in onRoad && (small || (worst.actual <= 1 && outdoors))) Severity.ERROR else Severity.WARNING, obstacle.x, obstacle.y, obstacle.z,
                "$label narrows the ${if (id in onRoad) "road (its paving)" else "way"} to ${worst.actual} block${if (worst.actual == 1) "" else "s"} (${list.maxOf { it.ideal }}${if (list.maxOf { it.ideal } > width + 1) "+" else ""} without it) " +
                    "where players walk past, at ${list.size} spot${if (list.size == 1) "" else "s"} such as [${worst.x}, ${floor(worst.floor).toInt()}, ${worst.z}]" +
                    (if (post) ": a post in the way" else "") + (if (list.maxOf { it.past } > 0) ", ${list.maxOf { it.past }} free past it" else ", nothing past it"),
                if (obstacle.furniture) "move it to the side of the way (against a wall or the kerb), or out of it" else "remove the block or move it to the edge",
                list.size * (width - worst.actual + 1.0) * (if (small) 2 else 1),
            )
        }
        // Posts standing in the middle of a road (a signpost in the walking line), free on both their sides.
        val roadSite = site(paved, true)
        for (f in furniture) {
            if (f.cells.isEmpty() || f.cells.map { it.x() to it.z() }.distinct().size != 1 || (f.surfaces.isNotEmpty() && "floor" !in f.surfaces)) continue
            val c = f.cells.minBy { it.y() }
            if ("f:${f.handle ?: f.entity ?: "${f.x},${f.y},${f.z}"}" in byObstacle) continue
            if (!grid.inside(c.x(), c.y() - 1, c.z()) || !pavedBlock(grid.type(c.x(), c.y() - 1, c.z())) || grid.solid(c.x(), c.y() - 1, c.z()).top < 0.5) continue
            val floor = c.y() - 1 + grid.solid(c.x(), c.y() - 1, c.z()).top
            val (a, b) = Passages.inWay(roadSite, c.x(), c.z(), floor, 2 * width + 3) ?: continue
            issues += Issue(
                "obstruction", Severity.WARNING, f.x, f.y, f.z,
                "${f.id} at [${f.x}, ${f.y}, ${f.z}] stands in the road, not at its edge ($a free on one side, $b on the other): players walking it bump into it",
                "move it to the road's edge (against a wall, the kerb or a corner)", 2.0,
            )
        }
        thin(grid, walk, ok, furniture, visuals, issues)
    }

    /**
     * Furniture collision cells next to where players walk that the model barely fills (a thin pole or an arm in a full
     * cell): players bump into air. Grouped by type: a definition's footprint fixes them all.
     */
    private fun thin(grid: Grid, walk: Walk, ok: BooleanArray, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val n = walk.nodes
        class Thin(val f: Furniture.Placed, val cell: com.sk89q.worldedit.math.BlockVector3, val fill: Double)
        val byType = LinkedHashMap<String, MutableList<Thin>>()
        for (f in furniture) {
            val m = visuals[f.entity]?.takeIf { it.solids.isNotEmpty() } ?: continue
            for (c in f.cells) {
                if (!grid.inside(c.x(), c.y(), c.z()) || !grid.shape(c.x(), c.y(), c.z()).full) continue
                // Beside a reached spot whose body is at the cell's height, or over a reached spot's floor (overhead).
                val beside = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).any { (dx, dz) ->
                    walk.column(c.x() + dx, c.z() + dz).any { ok[it] && c.y() - n[it].y in 0..1 }
                }
                if (!beside) continue
                val fill = Passages.cover(m.solids, c.x(), c.y(), c.z())
                if (fill < 0.15) { byType.getOrPut(f.id) { ArrayList() } += Thin(f, c, fill); break }
            }
        }
        for ((id, list) in byType) {
            val first = list.first()
            val pieces = list.map { it.f }.distinct()
            issues += Issue(
                "obstruction", Severity.WARNING, first.f.x, first.f.y, first.f.z,
                "${pieces.size} $id ${if (pieces.size == 1) "has" else "have"} a full collision cell whose plan its model covers only ${(list.maxOf { it.fill } * 100).roundToInt()}% of " +
                    "next to where players walk (players bump into air around a thin part), e.g. ${Box.fmt(first.cell)} of the one at [${first.f.x}, ${first.f.y}, ${first.f.z}]",
                "give that footprint cell a thinner collision block (a post or pane shape) or none, in $id's definition: it fixes all of them",
                pieces.size.toDouble(), key = "thin:$id",
            )
        }
    }

    // ---- Clutter ----------------------------------------------------------------------------------------------------

    fun clutter(grid: Grid, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val owner = HashMap<Long, Furniture.Placed>()
        furniture.forEach { f -> f.cells.forEach { owner[Checks.cellKey(it.x(), it.y(), it.z())] = f } }
        fun top(f: Furniture.Placed) = visuals[f.entity]?.let { it.max.y - f.y }
        fun boxes(f: Furniture.Placed) = visuals[f.entity]?.solids?.map { doubleArrayOf(it.min.x, it.min.y, it.min.z) to doubleArrayOf(it.max.x, it.max.y, it.max.z) }
        val pieces = furniture.filter { it.surfaces.isEmpty() || "floor" in it.surfaces }.map { f ->
            val v = visuals[f.entity]
            val cx = v?.let { (it.min.x + it.max.x) / 2 } ?: (f.x + 0.5)
            val cz = v?.let { (it.min.z + it.max.z) / 2 } ?: (f.z + 0.5)
            Clutter.Piece(f, cx, cz, f.seat || (f.interactive && boxes(f)?.let { Facing.twoFaced(it, Facing.front(f.yaw)) } == true))
        }
        // A sitter's legs go under a table (its legs and pole), not into a cabinet: the piece's model at knee height.
        val blocked = { x: Int, y: Int, z: Int ->
            val o = owner[Checks.cellKey(x, y, z)]
            when {
                // A tall piece (a cabinet, a fridge) filling the knee zone; tables, desks and counters take legs under them.
                o != null -> o.takeIf { t -> top(t)?.let { it > 1.35 } == true && visuals[t.entity]?.let { Passages.cover(it.solids, x, y, z, 0.15, 0.65) > 0.5 } != false }?.id
                grid.inside(x, y, z) && grid.shape(x, y, z).full -> Blocks.id(grid.type(x, y, z))
                else -> null
            }
        }
        for (f in Clutter.check(pieces, blocked = blocked)) {
            issues += Issue("clutter", if (f.error) Severity.ERROR else Severity.WARNING, f.at.x, f.at.y, f.at.z, f.text, f.hint, f.weight)
        }
    }

    // ---- Surface ----------------------------------------------------------------------------------------------------

    private val SOIL = setOf("grass_block", "dirt", "coarse_dirt", "podzol", "mycelium", "rooted_dirt", "moss_block", "mud", "snow_block", "farmland", "dirt_path")
    private val GRASS = setOf("grass_block", "podzol", "mycelium", "moss_block")
    private val ROCK = setOf(
        "stone", "andesite", "diorite", "granite", "tuff", "deepslate", "cobblestone", "mossy_cobblestone", "calcite", "cobbled_deepslate",
        "smooth_basalt", "blackstone", "basalt",
    )

    /**
     * Rules from their JSON form: `{slope: flat|gentle|steep|vertical|any, allow: [..], deny: [..], natural: true, label}`;
     * blocks as ids, `*` globs (`*_stairs`) or block tags (`#leaves`). Main thread (tags).
     */
    fun rules(list: List<com.google.gson.JsonObject>): List<Surfaces.Rule> = list.map { o ->
        fun matcher(key: String): ((String) -> Boolean)? {
            if (!o.has(key)) return null
            val patterns = o.getAsJsonArray(key).map { it.asString.removePrefix("minecraft:") }
            val tests = patterns.map { p ->
                when {
                    p.startsWith("#") -> {
                        val tag = Bukkit.getTag(Tag.REGISTRY_BLOCKS, NamespacedKey.minecraft(p.substring(1)), Material::class.java)
                            ?: throw games.qore.foreman.server.mcp.ToolError("Unknown block tag '$p'")
                        val ids = tag.values.map { it.key.key }.toSet();
                        { id: String -> id in ids }
                    }
                    "*" in p -> Regex(p.split("*").joinToString(".*") { Regex.escape(it) }).let { r -> { id: String -> r.matches(id) } }
                    else -> { id: String -> id == p }
                }
            }
            return { id -> tests.any { it(id) } }
        }
        val slope = o.get("slope")?.asString?.lowercase() ?: "any"
        Surfaces.Rule(
            if (slope == "any") null else runCatching { Surfaces.Slope.valueOf(slope.uppercase()) }.getOrElse { throw games.qore.foreman.server.mcp.ToolError("Unknown slope '$slope' (flat, gentle, steep, vertical, any)") },
            matcher("allow"), matcher("deny"), o.get("natural")?.asBoolean ?: true,
            o.get("label")?.asString ?: listOfNotNull(slope, o.get("allow")?.let { "allow $it" }, o.get("deny")?.let { "deny $it" }).joinToString(" "),
        )
    }

    /** [rules] over [grid]'s columns ([x0]..[x1], [z0]..[z1]); null rules: the natural preset. */
    fun surface(grid: Grid, rules: List<Surfaces.Rule>?, issues: MutableList<Issue>, x0: Int = grid.box.min.x(), z0: Int = grid.box.min.z(), x1: Int = grid.box.max.x(), z1: Int = grid.box.max.z()) {
        val tops = HashMap<Long, Int?>()
        val natural = HashMap<String, Boolean>()
        val site = object : Surfaces.Site {
            override fun top(x: Int, z: Int): Int? = tops.getOrPut((x.toLong() shl 32) or (z.toLong() and 0xffffffffL)) {
                val b = grid.box
                if (x < b.min.x() || x > b.max.x() || z < b.min.z() || z > b.max.z()) return@getOrPut null
                var y = b.max.y()
                while (y >= b.min.y()) {
                    val m = grid.type(x, y, z)
                    if (Blocks.isLiquid(m)) return@getOrPut null
                    if (!Blocks.isCover(m) && !Tag.LOGS.isTagged(m)) break
                    y--
                }
                if (y < b.min.y()) null else y
            }

            override fun block(x: Int, y: Int, z: Int) = Blocks.id(grid.type(x, y, z))
            override fun natural(id: String) = natural.getOrPut(id) { Material.matchMaterial(id)?.let { Blocks.isNaturalGround(it) } ?: false }
        }
        val preset = rules == null
        val used = rules ?: Surfaces.natural({ it in GRASS }, { it in ROCK })
        for (f in Surfaces.check(site, x0, z0, x1, z1, used, if (preset) { id: String -> id in SOIL } else null)) {
            issues += Issue("surface", Severity.WARNING, f.x, f.y, f.z, f.text, f.hint, f.count.toDouble())
        }
    }
}
