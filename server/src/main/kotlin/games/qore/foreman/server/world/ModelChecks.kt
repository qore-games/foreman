package games.qore.foreman.server.world

import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Material
import org.bukkit.block.data.Waterlogged
import org.bukkit.util.Vector
import org.joml.Vector3d
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The checks of models (furniture and displays, by the boxes of their elements: [Solid]) against players, blocks and
 * each other: furniture players walk into where it has no collision cell (`collision`), models going into each other
 * (`overlaps`), floor furniture sunk into, hanging off or floating over what it stands on and wall furniture wider than
 * its wall (`furniture`), lines such as cables through blocks and models or hanging from nothing (`objects`).
 */
object ModelChecks {
    /** A world object drawn along a line (a cable, a rope): its kind's [label], its [id] and the [points] it runs through. */
    class Line(val label: String, val id: String, val points: List<Vector3d>)

    /** How far a player may go into a model before it counts: about half their width. */
    const val WALK_IN = 0.25

    /** How far two models may go into each other unnoticed. */
    const val OVERLAP = 0.1

    /** Players stand 1.8 tall and step over what is lower than this above their floor. */
    private const val KNEE = 0.2
    private const val HEIGHT = 1.8

    private class Model(val label: String, val solids: List<Solid>, val min: Vector3d, val max: Vector3d, val furniture: Furniture.Placed?)

    private fun at(f: Furniture.Placed) = "[${f.x}, ${f.y}, ${f.z}]"

    /** The block at [x], [y], [z] shows something (the resource packs don't draw it as nothing: invisible collision). */
    private fun shown(grid: Grid, x: Int, y: Int, z: Int) = !Models.block(grid.data(x, y, z)).empty

    private fun fmt(v: Vector3d) = "[%.1f, %.1f, %.1f]".format(v.x, v.y, v.z)

    private fun model(f: Furniture.Placed, baked: Baked?) =
        baked?.takeIf { it.solids.isNotEmpty() }?.let { Model("${f.id} ${at(f)}", it.solids, it.min, it.max, f) }

    // ---- Collision ------------------------------------------------------------------------------------------------

    /**
     * How deep a player standing on [floor] in column ([x], [z]) gets into [solids] at most, and how high above that
     * floor what they meet reaches. [open] says which neighbour columns (dx, dz) they may lean into (their 0.6 wide
     * body reaches 0.3 past their column's sides). Positions: 5 × 5 over the column, and each element's centre as near
     * as they get to it (a sheet or a pole between two samples).
     */
    fun walkIn(solids: List<Solid>, x: Int, z: Int, floor: Double, open: (Int, Int) -> Boolean): Pair<Double, Double> {
        val lo = Vector3d(x - 0.3, floor + KNEE, z - 0.3)
        val hi = Vector3d(x + 1.3, floor + HEIGHT, z + 1.3)
        val near = solids.filter { it.near(lo, hi) }
        if (near.isEmpty()) return 0.0 to 0.0
        val x0 = if (open(-1, 0)) 0.0 else 0.3
        val x1 = if (open(1, 0)) 1.0 else 0.7
        val z0 = if (open(0, -1)) 0.0 else 0.3
        val z1 = if (open(0, 1)) 1.0 else 0.7
        var deepest = 0.0
        var reach = 0.0
        val positions = ArrayList<Pair<Double, Double>>()
        for (i in 0..4) for (j in 0..4) positions += x0 + (x1 - x0) * i / 4 to z0 + (z1 - z0) * j / 4
        for (s in near) positions += ((s.min.x + s.max.x) / 2 - x).coerceIn(x0, x1) to ((s.min.z + s.max.z) / 2 - z).coerceIn(z0, z1)
        for ((sx, sz) in positions) {
            // Leaning into a corner needs the diagonal column free too.
            val dx = if (sx < 0.3) -1 else if (sx > 0.7) 1 else 0
            val dz = if (sz < 0.3) -1 else if (sz > 0.7) 1 else 0
            if (dx != 0 && dz != 0 && !open(dx, dz)) continue
            val body = Solid.box(x + sx - 0.3, floor + KNEE, z + sz - 0.3, x + sx + 0.3, floor + HEIGHT, z + sz + 0.3)
            for (s in near) {
                val d = s.depth(body)
                if (d <= 0.05) continue
                deepest = max(deepest, d)
                reach = max(reach, min(s.max.y, floor + HEIGHT) - floor)
            }
        }
        return deepest to reach
    }

    /** The footprint offset (unrotated: front facing north) of the world cell [x], [y], [z] of furniture [f]. */
    private fun offset(f: Furniture.Placed, x: Int, y: Int, z: Int): String {
        val angle = Math.toRadians(Math.round(f.yaw / 90.0) * 90.0)
        val dx = (x - f.x).toDouble()
        val dz = (z - f.z).toDouble()
        val ox = (dx * cos(angle) + dz * sin(angle)).roundToInt()
        val oz = (-dx * sin(angle) + dz * cos(angle)).roundToInt()
        return "[$ox, ${y - f.y}, $oz]"
    }

    /** Furniture models players walk into: model above their knees and under their head where no cell stops them. */
    fun collision(walk: Walk, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val covered = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { covered += Checks.cellKey(it.x(), it.y(), it.z()) } }
        val n = walk.nodes
        // Standing in a furniture's cell (a thin upright, a low half) or on it is not walking into it.
        fun free(i: Int) = n[i].let { a ->
            a.kind != Walk.Kind.CLIMB && Checks.cellKey(a.x, a.y, a.z) !in covered && Checks.cellKey(a.x, floor(a.floor - 0.01).toInt(), a.z) !in covered
        }
        fun open(x: Int, z: Int, floor: Double) = walk.column(x, z).any { abs(n[it].floor - floor) <= 0.6 && free(it) }
        for (f in furniture) {
            // Wall furniture players brush against is the wall check's (decals bigger than their wall).
            if ("wall" in f.surfaces && "floor" !in f.surfaces) continue
            val m = model(f, visuals[f.entity]) ?: continue
            val spots = ArrayList<Triple<Walk.Node, Double, Double>>()
            for (x in floor(m.min.x - 0.3).toInt()..floor(m.max.x + 0.3).toInt()) for (z in floor(m.min.z - 0.3).toInt()..floor(m.max.z + 0.3).toInt()) {
                for (i in walk.column(x, z)) {
                    val a = n[i]
                    if (a.floor + HEIGHT <= m.min.y || a.floor + KNEE >= m.max.y || !free(i)) continue
                    // A cell of any furniture over their feet stops them too.
                    if (Checks.cellKey(x, a.y + 1, z) in covered) continue
                    val (depth, reach) = walkIn(m.solids, x, z, a.floor) { dx, dz -> open(x + dx, z + dz, a.floor) }
                    if (depth >= WALK_IN) spots += Triple(a, depth, reach)
                }
            }
            if (spots.isEmpty()) continue
            val reach = spots.maxOf { it.third }
            val cells = spots.distinctBy { (a, _, _) -> Triple(a.x, a.y, a.z) }
            issues += Issue(
                "collision", if (reach >= 0.6) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z,
                "Players walk into ${f.id}'s model at ${cells.size} spot${if (cells.size == 1) "" else "s"} without collision " +
                    "(up to ${"%.1f".format(reach)} above the floor, ${"%.2f".format(spots.maxOf { it.second })} deep): " +
                    cells.take(8).joinToString(" ") { (a, _, _) -> a.at() } + (if (cells.size > 8) " …" else "") +
                    "; footprint offsets facing north: " + cells.take(8).joinToString(" ") { (a, _, _) -> offset(f, a.x, a.y, a.z) } +
                    ". Give it collision cells there (its definition's footprint) or move it",
            )
        }
    }

    /** What a floor furniture type's model (rooted at the origin, facing north) and its [footprint] say of each other. */
    class Audit(val walkIn: List<Triple<Int, Int, Int>>, val reach: Double, val empty: List<Triple<Int, Int, Int>>, val fill: List<String>)

    /**
     * [solids] of a furniture model standing on an open floor at y 0 with its [footprint] cells: the floor cells where
     * players walk into the model, and the footprint cells it doesn't fill (invisible walls).
     */
    fun audit(solids: List<Solid>, footprint: List<Vector>): Audit {
        val cells = footprint.map { Triple(it.blockX, it.blockY, it.blockZ) }
        val blocked = cells.filter { it.second == 0 }.map { it.first to it.third }.toSet()
        val lo = solids.fold(Vector3d(Double.MAX_VALUE)) { a, s -> a.min(s.min) }
        val hi = solids.fold(Vector3d(-Double.MAX_VALUE)) { a, s -> a.max(s.max) }
        // Where players walk into it; then again with the cells the model is in taken (they get collision): a column only
        // leaned into from its neighbour drops out.
        fun pass(taken: Set<Pair<Int, Int>>): List<Pair<Pair<Int, Int>, Double>> {
            val out = ArrayList<Pair<Pair<Int, Int>, Double>>()
            if (solids.isNotEmpty()) for (x in floor(lo.x - 0.3).toInt()..floor(hi.x + 0.3).toInt()) for (z in floor(lo.z - 0.3).toInt()..floor(hi.z + 0.3).toInt()) {
                if (x to z in taken) continue
                val (depth, r) = walkIn(solids, x, z, 0.0) { dx, dz -> (x + dx to z + dz) !in taken }
                if (depth >= WALK_IN) out += (x to z) to r
            }
            return out
        }
        fun inside(c: Pair<Int, Int>) = Solid.box(c.first.toDouble(), KNEE, c.second.toDouble(), c.first + 1.0, HEIGHT, c.second + 1.0)
            .let { cell -> solids.any { it.depth(cell) >= 0.05 } }
        val first = pass(blocked)
        val filled = first.map { it.first }.filter(::inside).toSet()
        val found = first.filter { it.first in filled } + pass(blocked + filled)
        val walkIn = found.map { (c, _) -> Triple(c.first, 0, c.second) }.distinct().sortedWith(compareBy({ it.first }, { it.third }))
        val reach = found.maxOfOrNull { it.second } ?: 0.0
        val empty = cells.filter { (x, y, z) ->
            val cell = Solid.box(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0)
            solids.none { it.depth(cell) >= 0.05 }
        }
        return Audit(walkIn, reach, empty, walkIn.map { (x, _, z) -> fill(solids, x, z) })
    }

    /** What part of floor column ([x], [z]) the model's bounds fill under a player's height, from its corner (0..1). */
    private fun fill(solids: List<Solid>, x: Int, z: Int): String {
        val lo = Vector3d(x.toDouble(), 0.0, z.toDouble())
        val hi = Vector3d(x + 1.0, HEIGHT, z + 1.0)
        val a = Vector3d(Double.MAX_VALUE)
        val b = Vector3d(-Double.MAX_VALUE)
        for (s in solids) if (s.near(lo, hi)) {
            a.min(Vector3d(s.min).max(lo))
            b.max(Vector3d(s.max).min(hi))
        }
        if (a.x > b.x) return "[$x, 0, $z]"
        return "[$x, 0, $z] x %.2f..%.2f z %.2f..%.2f y %.2f..%.2f".format(a.x - x, b.x - x, a.z - z, b.z - z, a.y, b.y)
    }

    // ---- Overlaps -------------------------------------------------------------------------------------------------

    /**
     * Furniture models going into each other or into a display's model. Left out: displays not saved with the world (a
     * plugin's parts of its furniture), those [skip] names (world objects drawn with them, checked as objects) and flat
     * ones (wall finishes, decals).
     */
    fun overlaps(furniture: List<Furniture.Placed>, shown: List<Displays.Shown>, skip: Set<UUID>, issues: MutableList<Issue>) {
        val visuals = shown.associateBy { it.id }
        val mine = furniture.mapNotNull { f -> model(f, visuals[f.entity]?.baked) }
        val roots = furniture.mapNotNull { it.entity }.toSet()
        val others = shown.filter { d ->
            d.saved && d.id !in roots && d.id !in skip && d.baked.solids.isNotEmpty() &&
                d.baked.max.let { hi -> d.baked.min.let { lo -> minOf(hi.x - lo.x, hi.y - lo.y, hi.z - lo.z) >= 0.03 } }
        }.map { d ->
            val c = Vector3d(d.baked.min).add(d.baked.max).mul(0.5)
            Model("display ${d.what.removePrefix("minecraft:")} at ${fmt(c)}", d.baked.solids, d.baked.min, d.baked.max, null)
        }
        val all = mine + others
        for (i in mine.indices) for (j in i + 1 until all.size) {
            val a = all[i]
            val b = all[j]
            if (!overlapping(a.min, a.max, b.min, b.max, OVERLAP)) continue
            var deepest = 0.0
            var where: Vector3d? = null
            for (sa in a.solids) {
                if (!sa.near(b.min, b.max, OVERLAP)) continue
                for (sb in b.solids) {
                    if (!sa.near(sb, OVERLAP)) continue
                    val d = sa.depth(sb)
                    if (d <= deepest) continue
                    deepest = d
                    where = Vector3d(sa.min).max(sb.min).add(Vector3d(sa.max).min(sb.max)).mul(0.5)
                }
            }
            if (deepest < OVERLAP) continue
            val p = where!!
            issues += Issue(
                "overlaps", if (deepest >= 0.3) Severity.ERROR else Severity.WARNING, floor(p.x).toInt(), floor(p.y).toInt(), floor(p.z).toInt(),
                "The models of ${a.label} and ${b.label} go ${"%.2f".format(deepest)} into each other around ${fmt(p)}: move or turn one",
            )
        }
    }

    private fun overlapping(a0: Vector3d, a1: Vector3d, b0: Vector3d, b1: Vector3d, by: Double) =
        a0.x < b1.x - by && b0.x < a1.x - by && a0.y < b1.y - by && b0.y < a1.y - by && a0.z < b1.z - by && b0.z < a1.z - by

    // ---- Standing -------------------------------------------------------------------------------------------------

    /**
     * Floor furniture whose model sinks into the blocks it stands on, hangs over air or water at its edge, or floats
     * above its floor; per column under the model's base (its lowest 0.3), against the blocks there.
     */
    fun standing(grid: Grid, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val cells = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { cells += Checks.cellKey(it.x(), it.y(), it.z()) } }
        for (f in furniture) {
            if (f.surfaces.isNotEmpty() && "floor" !in f.surfaces) continue
            val m = model(f, visuals[f.entity]) ?: continue
            val bottom = m.min.y
            // Hung on a wall or under a ceiling, or buried (the furniture check reports that).
            if (bottom > f.y + 0.35 || bottom < f.y - 2.5) continue
            val own = f.cells.map { Checks.cellKey(it.x(), it.y(), it.z()) }.toSet()
            val sunk = ArrayList<Triple<Int, Int, Double>>()
            val loose = ArrayList<Pair<Int, Int>>()
            var wet = false
            val held = HashSet<Pair<Int, Int>>()
            var gap = Double.MAX_VALUE
            var base = 0.0
            for (x in floor(m.min.x).toInt()..floor(m.max.x - 1e-6).toInt()) for (z in floor(m.min.z).toInt()..floor(m.max.z - 1e-6).toInt()) {
                // The model in this column (well inside it, not an edge reaching over) and its lowest point there.
                val column = Solid.box(x + 0.05, m.min.y - 1, z + 0.05, x + 0.95, m.max.y + 1, z + 0.95)
                val b = m.solids.filter { it.depth(column) >= 0.15 }.minOfOrNull { it.min.y } ?: continue
                if (b > bottom + 0.3) continue
                base = b
                // The surface under the column: the first block down from the root's level, past the furniture's own cells and
                // what the packs draw as nothing (another furniture's cells stand for its model).
                var top: Double? = null
                var water = false
                var wall = false
                for (yy in f.y downTo floor(b - 0.7).toInt()) {
                    val key = Checks.cellKey(x, yy, z)
                    if (key in own || (key !in cells && !shown(grid, x, yy, z))) continue
                    val data = grid.data(x, yy, z)
                    if (Blocks.isLiquid(data.material) || (data as? Waterlogged)?.isWaterlogged == true) water = true
                    // Under the column's middle: a slab's half, a stair's step there.
                    val boxes = grid.shape(x, yy, z).boxes.filter { it.maxX >= 0.3 && it.minX <= 0.7 && it.maxZ >= 0.3 && it.minZ <= 0.7 }
                    if (boxes.isEmpty()) continue
                    top = yy + boxes.maxOf { it.maxY }
                    // A block standing at its own level: the model goes into a wall, a step or another furniture (the furniture
                    // and overlaps checks').
                    wall = yy == f.y && top > f.y + 0.5
                    break
                }
                if (wall) continue
                when {
                    top == null -> { loose += x to z; if (water) wet = true }
                    top - b >= 0.1 -> { sunk += Triple(x, z, top - b); held += x to z }
                    else -> {
                        held += x to z
                        // The broad base decides which columns need support. Even a one-pixel foot
                        // in one of them can carry it. A foot over another column cannot.
                        val foot = if (b - top >= 0.1 && bottom < b) FinishChecks.footHeight(m.solids, column, b) else b
                        gap = min(gap, foot - top)
                    }
                }
            }
            if (sunk.isNotEmpty()) {
                val worst = sunk.maxOf { it.third }
                issues += Issue(
                    "furniture", if (worst >= 0.25) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z,
                    "${f.id}'s model sinks up to ${"%.2f".format(worst)} into the blocks under it in ${sunk.size} column${if (sunk.size == 1) "" else "s"} (" +
                        sunk.take(6).joinToString(" ") { (x, z, _) -> "[$x, $z]" } + (if (sunk.size > 6) " …" else "") +
                        "): stand it on top of them, or raise its model in its definition",
                )
            }
            // A base over a gap between two banks or two supports (a bridge, a plank) spans it; one off an edge hangs.
            val hanging = loose.filter { (x, z) ->
                val alongX = held.any { it.first < x } && held.any { it.first > x }
                val alongZ = held.any { it.second < z } && held.any { it.second > z }
                !alongX && !alongZ
            }
            when {
                held.isEmpty() && loose.isNotEmpty() -> issues += Issue(
                    "furniture", Severity.ERROR, f.x, f.y, f.z,
                    "${f.id} stands on nothing: no block under its base (y ${"%.2f".format(base)})${if (wet) ", only water" else ""}. Put it on the floor or give it a support",
                )

                hanging.isNotEmpty() -> issues += Issue(
                    "furniture", Severity.ERROR, f.x, f.y, f.z,
                    "${f.id}'s base hangs over ${if (wet) "water" else "air"} at its edge in ${hanging.size} column${if (hanging.size == 1) "" else "s"} (" +
                        hanging.take(6).joinToString(" ") { (x, z) -> "[$x, $z]" } + (if (hanging.size > 6) " …" else "") + "): move it onto the floor",
                )

                sunk.isEmpty() && loose.isEmpty() && held.isNotEmpty() && gap >= 0.1 && gap != Double.MAX_VALUE -> issues += Issue(
                    "furniture", Severity.WARNING, f.x, f.y, f.z, "${f.id} floats ${"%.2f".format(gap)} above what it stands on: lower it or fix its model's offset",
                )
            }
        }
    }

    // ---- Wall furniture -------------------------------------------------------------------------------------------

    /** Wall furniture (signs, posters, decals) wider or taller than the wall face behind it. */
    fun decals(grid: Grid, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val owned = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { owned += Checks.cellKey(it.x(), it.y(), it.z()) } }
        for (f in furniture) {
            if ("wall" !in f.surfaces) continue
            val baked = visuals[f.entity] ?: continue
            val lo = baked.min
            val hi = baked.max
            // Standing on the floor, it is floor furniture here.
            if ("floor" in f.surfaces && lo.y <= f.y + 0.1) continue
            val dx = hi.x - lo.x
            val dz = hi.z - lo.z
            val thinX = dx <= 0.5 && dx < dz
            val thinZ = dz <= 0.5 && dz < dx
            if (!thinX && !thinZ) continue
            // Its face as (u along the wall, y): the wall behind is the block side it lies against, on one side or the other.
            val u0 = if (thinX) lo.z else lo.x
            val u1 = if (thinX) hi.z else hi.x
            class Side(val wall: Double, val open: Double, val cells: List<String>)
            fun side(back: Double, step: Int): Side? {
                val b = if (step < 0) floor(back + 0.25).toInt() - 1 else floor(back - 0.25).toInt() + 1
                if (abs(back - (if (step < 0) b + 1.0 else b.toDouble())) > 0.3) return null
                var wall = 0.0
                var open = 0.0
                val cells = ArrayList<String>()
                for (y in floor(lo.y).toInt()..floor(hi.y - 1e-6).toInt()) for (u in floor(u0).toInt()..floor(u1 - 1e-6).toInt()) {
                    val area = (min(hi.y, y + 1.0) - max(lo.y, y.toDouble())) * (min(u1, u + 1.0) - max(u0, u.toDouble()))
                    if (area <= 1e-6) continue
                    val x = if (thinX) b else u
                    val z = if (thinX) u else b
                    val shape = grid.shape(x, y, z)
                    // A face toward the furniture (the block's boxes reach the side it lies against) players see, or a
                    // furniture's cell (its model is the wall).
                    val seen = shown(grid, x, y, z) || Checks.cellKey(x, y, z) in owned
                    val face = !grid.openable(x, y, z) && seen && shape.boxes.any { box ->
                        if (thinX) (if (step < 0) box.maxX >= 0.95 else box.minX <= 0.05) else (if (step < 0) box.maxZ >= 0.95 else box.minZ <= 0.05)
                    }
                    if (face) wall += area else { open += area; cells += "[$x, $y, $z]" }
                }
                return Side(wall, open, cells)
            }
            val sides = listOfNotNull(side(if (thinX) lo.x else lo.z, -1), side(if (thinX) hi.x else hi.z, 1))
            val s = sides.maxByOrNull { it.wall } ?: continue
            val total = s.wall + s.open
            if (total <= 0 || s.wall < total * 0.15 || s.open < 0.05) continue
            val cells = s.cells.take(6).joinToString(" ")
            issues += Issue(
                "furniture", if (s.open >= total * 0.25) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z,
                "${f.id} (${Displays.describe(lo, hi)}) is bigger than the wall behind it: ${(s.open * 100 / total).roundToInt()}% of it has no wall " +
                    "there ($cells${if (s.cells.size > 6) " …" else ""}). Use a smaller one or hang it on a wider wall",
            )
        }
    }

    // ---- Lines ----------------------------------------------------------------------------------------------------

    /**
     * Line objects (cables, ropes, chains) passing through solid blocks or furniture and display models, and ends
     * touching neither a block, a model nor another line. Blocks of furniture cells are left to their models.
     */
    fun lines(
        grid: Grid, lines: List<Line>, furniture: List<Furniture.Placed>, shown: List<Displays.Shown>, skip: Set<UUID>, issues: MutableList<Issue>,
    ) {
        if (lines.isEmpty()) return
        val visuals = shown.associateBy { it.id }
        val cells = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { cells += Checks.cellKey(it.x(), it.y(), it.z()) } }
        val roots = furniture.mapNotNull { it.entity }.toSet()
        val models = furniture.mapNotNull { f -> model(f, visuals[f.entity]?.baked) } +
            shown.filter { it.saved && it.id !in roots && it.id !in skip && it.baked.solids.isNotEmpty() }
                .map { Model("display ${it.what.removePrefix("minecraft:")}", it.baked.solids, it.baked.min, it.baked.max, null) }
        // Models by the blocks their bounds cover.
        val index = HashMap<Long, MutableList<Model>>()
        for (m in models) {
            if ((m.max.x - m.min.x) * (m.max.y - m.min.y) * (m.max.z - m.min.z) > 4096) continue
            for (x in floor(m.min.x).toInt()..floor(m.max.x).toInt()) for (y in floor(m.min.y).toInt()..floor(m.max.y).toInt()) for (z in floor(m.min.z).toInt()..floor(m.max.z).toInt())
                index.getOrPut(Checks.cellKey(x, y, z)) { ArrayList() } += m
        }
        fun near(p: Vector3d) = index[Checks.cellKey(floor(p.x).toInt(), floor(p.y).toInt(), floor(p.z).toInt())].orEmpty()
        fun solidAt(p: Vector3d, margin: Double): Material? {
            val x = floor(p.x).toInt(); val y = floor(p.y).toInt(); val z = floor(p.z).toInt()
            if (!grid.inside(x, y, z) || Checks.cellKey(x, y, z) in cells || grid.openable(x, y, z) || !shown(grid, x, y, z)) return null
            val lx = p.x - x; val ly = p.y - y; val lz = p.z - z
            return if (grid.shape(x, y, z).boxes.any { b ->
                    lx > b.minX + margin && lx < b.maxX - margin && ly > b.minY + margin && ly < b.maxY - margin && lz > b.minZ + margin && lz < b.maxZ - margin
                }) grid.type(x, y, z) else null
        }
        // An end is held by a block or a model within this, or by another line.
        val reach = 0.2
        fun held(p: Vector3d, self: Line): Boolean {
            for (x in floor(p.x - reach).toInt()..floor(p.x + reach).toInt()) for (y in floor(p.y - reach).toInt()..floor(p.y + reach).toInt()) for (z in floor(p.z - reach).toInt()..floor(p.z + reach).toInt()) {
                if (Checks.cellKey(x, y, z) in cells || grid.openable(x, y, z) || !shown(grid, x, y, z)) continue
                if (grid.shape(x, y, z).boxes.any { b ->
                        p.x > x + b.minX - reach && p.x < x + b.maxX + reach && p.y > y + b.minY - reach && p.y < y + b.maxY + reach && p.z > z + b.minZ - reach && p.z < z + b.maxZ + reach
                    }) return true
            }
            val around = Solid.box(p.x - reach, p.y - reach, p.z - reach, p.x + reach, p.y + reach, p.z + reach)
            val candidates = HashSet<Model>()
            for (x in floor(p.x - reach).toInt()..floor(p.x + reach).toInt()) for (y in floor(p.y - reach).toInt()..floor(p.y + reach).toInt()) for (z in floor(p.z - reach).toInt()..floor(p.z + reach).toInt())
                index[Checks.cellKey(x, y, z)]?.let { candidates += it }
            if (candidates.any { m -> m.solids.any { it.depth(around) > 0.0 } }) return true
            return lines.any { o -> o !== self && o.points.zipWithNext().any { (a, b) -> distance(p, a, b) <= reach } }
        }
        for (line in lines) {
            val pts = line.points
            if (pts.size < 2) continue
            val name = "${line.label} ${fmt(pts.first())} to ${fmt(pts.last())}"
            // Samples every 0.1 along it, each with what it is inside of.
            class Sample(val p: Vector3d, val block: Material?, val models: List<Model>)
            val samples = ArrayList<Sample>()
            for ((a, b) in pts.zipWithNext()) {
                val l = a.distance(b)
                var t = 0.0
                while (t < l) {
                    val p = Vector3d(a).lerp(b, t / l)
                    samples += Sample(p, solidAt(p, 0.04), near(p).filter { m -> m.solids.any { it.contains(p, 0.04) } })
                    t += 0.1
                }
            }
            // Its ends go into what holds them (a post, a lamp): from each end, the run inside something is theirs.
            fun inside(s: Sample) = s.block != null || s.models.isNotEmpty()
            val first = samples.indexOfFirst { !inside(it) }.let { if (it < 0) samples.size else max(it, 3) }
            val last = samples.indexOfLast { !inside(it) }.let { min(it, samples.size - 4) }
            val blocks = LinkedHashMap<Long, Pair<Vector3d, Material>>()
            val through = LinkedHashMap<String, Vector3d>()
            for (i in first..last) {
                val s = samples[i]
                s.block?.let { mat -> blocks.putIfAbsent(Checks.cellKey(floor(s.p.x).toInt(), floor(s.p.y).toInt(), floor(s.p.z).toInt()), s.p to mat) }
                s.models.forEach { m -> through.putIfAbsent(m.label, s.p) }
            }
            val at = pts.first()
            if (blocks.isNotEmpty()) issues += Issue(
                "objects", Severity.ERROR, floor(at.x).toInt(), floor(at.y).toInt(), floor(at.z).toInt(),
                "$name (${line.id}) passes through blocks: " + blocks.values.take(6).joinToString(", ") { (p, mat) -> "${Blocks.id(mat)} at ${fmt(p)}" } +
                    (if (blocks.size > 6) " and ${blocks.size - 6} more" else "") + ". Move its ends or change its sag",
            )
            if (through.isNotEmpty()) issues += Issue(
                "objects", Severity.ERROR, floor(at.x).toInt(), floor(at.y).toInt(), floor(at.z).toInt(),
                "$name (${line.id}) passes through the model of " + through.entries.take(6).joinToString(", ") { (label, p) -> "$label at ${fmt(p)}" } +
                    ". Move its ends or change its sag",
            )
            val loose = listOf(pts.first(), pts.last()).filter { !held(it, line) }
            if (loose.isNotEmpty()) issues += Issue(
                "objects", Severity.ERROR, floor(loose[0].x).toInt(), floor(loose[0].y).toInt(), floor(loose[0].z).toInt(),
                "$name (${line.id}): ${if (loose.size == 2) "both ends hang" else "its end at ${fmt(loose[0])} hangs"} from nothing " +
                    "(no block, model nor other line within $reach). Attach ${if (loose.size == 2) "them" else "it"} to a wall, a ceiling or a fixture",
            )
        }
    }

    /** From [p] to the segment [a]..[b]. */
    private fun distance(p: Vector3d, a: Vector3d, b: Vector3d): Double {
        val ab = Vector3d(b).sub(a)
        val l = ab.lengthSquared()
        val t = if (l < 1e-12) 0.0 else (Vector3d(p).sub(a).dot(ab) / l).coerceIn(0.0, 1.0)
        return Vector3d(a).fma(t, ab).distance(p)
    }
}
