package games.qore.foreman.server.world

import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Material
import org.joml.Matrix3d
import org.joml.Vector3d
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The checks of what a place shows besides its blocks ([Scene] pieces): the same thing shown twice (`duplicates`),
 * displays and models sunk into blocks and frames framing nothing (`sunk`), and models held by nothing
 * (`floating_models`).
 */
object SceneChecks {
    /** How far a piece may go into a block unnoticed (a flush decal, a pixel of overlap). */
    const val FLUSH = 0.12

    /** Pieces bigger than this on a side (painted skies, backdrops) are left out of the sunk and floating checks. */
    private const val HUGE = 12.0

    /** Tags that say a piece is meant to hang in the air. */
    val FLOAT_TAGS = setOf("floats", "foreman.floats", "foreman:floats")

    /** A piece's cells: the blocks its solids' bounds cover. */
    private fun cells(p: Scene.Piece, grow: Double = 0.0): Sequence<Long> = sequence {
        for (s in p.solids) for (x in floor(s.min.x - grow).toInt()..floor(s.max.x + grow).toInt())
            for (y in floor(s.min.y - grow).toInt()..floor(s.max.y + grow).toInt())
                for (z in floor(s.min.z - grow).toInt()..floor(s.max.z + grow).toInt()) yield(Checks.cellKey(x, y, z))
    }

    /** Pieces by the cells they cover, the [HUGE] ones apart. */
    class Index(val pieces: List<Scene.Piece>) {
        private val byCell = HashMap<Long, MutableList<Int>>()
        val huge = ArrayList<Int>()

        init {
            pieces.forEachIndexed { i, p ->
                val s = p.size
                if (s.x * s.y * s.z > 4096 || max(s.x, max(s.y, s.z)) > 64) huge += i
                else cells(p).distinct().forEach { byCell.getOrPut(it) { ArrayList() } += i }
            }
        }

        fun at(x: Int, y: Int, z: Int): List<Int> = byCell[Checks.cellKey(x, y, z)].orEmpty()

        /** The pieces whose cells meet the box [lo]..[hi]. */
        fun near(lo: Vector3d, hi: Vector3d): Set<Int> {
            val out = HashSet<Int>(huge)
            for (x in floor(lo.x).toInt()..floor(hi.x).toInt()) for (y in floor(lo.y).toInt()..floor(hi.y).toInt()) for (z in floor(lo.z).toInt()..floor(hi.z).toInt())
                byCell[Checks.cellKey(x, y, z)]?.let { out += it }
            return out
        }
    }

    private fun shown(grid: Grid, x: Int, y: Int, z: Int) = !Models.block(grid.data(x, y, z)).empty

    /** The plane a flat piece lies in: the normal of its biggest element's two longest edges. */
    fun normal(p: Scene.Piece): Vector3d? {
        val s = p.solids.maxByOrNull { area(it) } ?: return null
        val edges = listOf(s.a, s.b, s.c).sortedByDescending { it.length() }
        val n = Vector3d(edges[0]).cross(edges[1])
        return if (n.length() < 1e-9) null else n.normalize()
    }

    private fun area(s: Solid): Double {
        val l = listOf(s.a.length(), s.b.length(), s.c.length()).sortedDescending()
        return l[0] * l[1]
    }

    private fun volume(s: Solid) = abs(Vector3d(s.a).dot(Vector3d(s.b).cross(s.c)))

    /** Flat: a board, a poster, a screen, a text (thinnest side a quarter of the next at most, that one 0.5 or more). */
    fun flat(p: Scene.Piece): Boolean {
        if (p.kind == Scene.Kind.TEXT) return true
        val n = normal(p) ?: return false
        val s = p.size
        val thick = abs(s.x * n.x) + abs(s.y * n.y) + abs(s.z * n.z)
        val sides = listOf(s.x, s.y, s.z).sorted()
        return thick <= max(0.3, sides[1] * 0.25) && sides[1] >= 0.5
    }

    private fun signature(p: Scene.Piece): String {
        val s = p.size
        val sides = listOf(s.x, s.y, s.z).sorted().joinToString(",") { ((it * 10).roundToInt()).toString() }
        return if (p.kind == Scene.Kind.TEXT) p.what else "${p.what}|$sides"
    }

    private fun fmt(v: Vector3d) = "[%.1f, %.1f, %.1f]".format(v.x, v.y, v.z)

    // ---- Duplicates -----------------------------------------------------------------------------------------------

    /**
     * The same thing shown twice: two pieces of one kind and size at one spot (a copy left behind), and two copies of
     * one flat piece (a board, a sign, a text) side by side on one wall, apart or overlapping. Rows of three or more
     * and tiles laid edge to edge are patterns, left out; two furniture at one spot are clutter's.
     */
    fun duplicates(pieces: List<Scene.Piece>, issues: MutableList<Issue>) {
        val bySig = pieces.withIndex().groupBy { signature(it.value) }.values.filter { it.size >= 2 }
        class Pair2(val a: Int, val b: Int, val spot: Boolean, val text: String)
        val pairs = ArrayList<Pair2>()
        // Copies at one spot: by the first of them.
        val same = LinkedHashMap<Int, MutableSet<Int>>()
        for (group in bySig) {
            // Side-by-side partners of each flat piece in the group, to leave rows out.
            val partners = HashMap<Int, MutableList<Int>>()
            for (i in group.indices) for (j in i + 1 until group.size) {
                val (ia, a) = group[i]
                val (ib, b) = group[j]
                val d = a.center.distance(b.center)
                if (d < 0.3) {
                    if (a.kind == Scene.Kind.FURNITURE && b.kind == Scene.Kind.FURNITURE) continue
                    same.getOrPut(ia) { linkedSetOf(ia) } += ib
                    continue
                }
                if (!a.saved || !b.saved || !flat(a) || !flat(b)) continue
                val na = normal(a) ?: Vector3d(0.0, 0.0, 1.0)
                val nb = normal(b) ?: na
                if (abs(na.dot(nb)) < 0.95) continue
                val off = Vector3d(b.center).sub(a.center)
                if (abs(off.dot(na)) > 0.6) continue
                val width = max(max(a.size.x, a.size.z), a.size.y)
                if (d > width * 1.6 + 0.5) continue
                // Two lengths of one line (a beam, a trim laid in pieces) continue each other.
                val long = a.solids.maxByOrNull { area(it) }?.let { e -> listOf(e.a, e.b, e.c).sortedByDescending { it.length() } }
                if (long != null && long[0].length() >= 2.5 * long[1].length() && abs(Vector3d(off).normalize().dot(Vector3d(long[0]).normalize())) > 0.95) continue
                partners.getOrPut(ia) { ArrayList() } += ib
                partners.getOrPut(ib) { ArrayList() } += ia
            }
            for ((ia, list) in partners) for (ib in list) {
                if (ib < ia || partners[ia]!!.size > 1 || partners[ib]!!.size > 1) continue
                val a = pieces[ia]; val b = pieces[ib]
                val gap = gap(a, b)
                // Tiles laid edge to edge are one surface.
                if (abs(gap) < 0.05 && a.kind != Scene.Kind.TEXT) continue
                val how = if (gap < 0) "overlapping by ${"%.1f".format(-gap)}" else "${"%.1f".format(gap)} apart"
                pairs += Pair2(ia, ib, false, "the same ${a.what} twice side by side on one wall ($how): ${a.label} and ${b.label}")
            }
        }
        val counted = HashSet<Int>()
        for ((first, set) in same) {
            if (first in counted) continue
            counted += set
            val a = pieces[first]
            pairs += Pair2(first, set.last(), true, "${a.what} is shown ${set.size} times at ${a.at()} (entities ${set.joinToString(", ") { pieces[it].key.substringAfterLast(':') }})")
        }
        // One finding per place: a board's frame and its text left behind together are one copy.
        val parent = IntArray(pairs.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; return r }
        for (i in pairs.indices) for (j in i + 1 until pairs.size) {
            if (pieces[pairs[i].a].center.distance(pieces[pairs[j].a].center) <= 3.0) parent[root(i)] = root(j)
        }
        for (cluster in pairs.indices.groupBy { root(it) }.values) {
            val list = cluster.map { pairs[it] }
            val spot = list.any { it.spot }
            val first = pieces[list.first().b]
            val c = first.center
            issues += Issue(
                "duplicates", if (spot || list.any { it.text.contains("overlapping") }) Severity.ERROR else Severity.WARNING,
                floor(c.x).toInt(), floor(c.y).toInt(), floor(c.z).toInt(),
                list.joinToString("; ") { it.text },
                if (spot) "remove the extra entities (all but the first of each), and the generator step that spawns them again without removing the old ones" else "remove one copy (likely the one left from an older layout), or make the second say something else",
                10.0 + list.size,
            )
        }
    }

    /** The gap between [a] and [b]'s bounds along the line between them (negative: they overlap). */
    private fun gap(a: Scene.Piece, b: Scene.Piece): Double {
        val gx = max(a.min.x, b.min.x) - min(a.max.x, b.max.x)
        val gy = max(a.min.y, b.min.y) - min(a.max.y, b.max.y)
        val gz = max(a.min.z, b.min.z) - min(a.max.z, b.max.z)
        val g = max(gx, max(gy, gz))
        return if (g >= 0) g else g
    }

    // ---- Sunk -----------------------------------------------------------------------------------------------------

    /**
     * Displays and ModelEngine models going into solid blocks beyond a decal's flush tolerance, with how much of them
     * is inside (furniture is embedded's); and frames framing nothing: a hollow flat piece on a wall with nothing in
     * its middle (a bracket left of a removed board).
     */
    fun sunk(grid: Grid, pieces: List<Scene.Piece>, furniture: List<Furniture.Placed>, issues: MutableList<Issue>) {
        val cells = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { cells += Checks.cellKey(it.x(), it.y(), it.z()) } }
        fun blocking(x: Int, y: Int, z: Int) = grid.inside(x, y, z) && Checks.cellKey(x, y, z) !in cells && !grid.shape(x, y, z).empty &&
            grid.type(x, y, z) != Material.BARRIER && !grid.openable(x, y, z) && shown(grid, x, y, z)
        val index = Index(pieces)
        for (p in pieces) {
            if (p.kind != Scene.Kind.DISPLAY && p.kind != Scene.Kind.MODEL) continue
            if (!p.saved || max(p.size.x, max(p.size.y, p.size.z)) > HUGE || !grid.inside(floor(p.center.x).toInt(), floor(p.center.y).toInt(), floor(p.center.z).toInt())) continue
            // A block display laid flat over blocks is cladding (a facet's panel over its steps); a block cube in a wall is wasted.
            val block = p.kind == Scene.Kind.DISPLAY && ':' !in p.what
            if (block && flat(p)) continue
            val blocks = ArrayList<Pair<com.sk89q.worldedit.math.BlockVector3, List<Solid>>>()
            for (x in floor(p.min.x).toInt()..floor(p.max.x - 1e-6).toInt()) for (y in floor(p.min.y).toInt()..floor(p.max.y - 1e-6).toInt())
                for (z in floor(p.min.z).toInt()..floor(p.max.z - 1e-6).toInt())
                    if (blocking(x, y, z)) blocks += com.sk89q.worldedit.math.BlockVector3.at(x, y, z) to grid.shape(x, y, z).boxes.map {
                        Solid.box(x + it.minX, y + it.minY, z + it.minZ, x + it.maxX, y + min(it.maxY, 1.0), z + it.maxZ)
                    }
            if (blocks.isNotEmpty()) {
                val (depth, where) = Embedded.deepest(p.solids, blocks)
                if (where != null && depth >= FLUSH) {
                    val inside = inside(p, blocks.flatMap { it.second })
                    if (if (block) inside >= 0.5 else (inside >= 0.15 || depth >= 0.3)) {
                        val c = p.center
                        val away = away(c, where)
                        issues += Issue(
                            "sunk", if (inside >= 0.35 || depth >= 0.4) Severity.ERROR else Severity.WARNING,
                            floor(c.x).toInt(), floor(c.y).toInt(), floor(c.z).toInt(),
                            "${p.label} is ${(inside * 100).roundToInt()}% inside blocks, up to ${"%.2f".format(depth)} into " +
                                "${Blocks.id(grid.type(where.x(), where.y(), where.z()))} at ${Box.fmt(where)}",
                            "pull it ${"%.2f".format(depth + 0.03)} $away (out of the block) or shrink it; cladding meant to cover those blocks: ignore",
                            depth * 10 + inside * 10,
                        )
                    }
                }
            }
            if (p.kind == Scene.Kind.DISPLAY) frame(grid, p, index, ::blocking)?.let { issues += it }
        }
    }

    /** The share of [p]'s volume inside [boxes] (elements sampled 3 × 3 × 3, planes by their area). */
    private fun inside(p: Scene.Piece, boxes: List<Solid>): Double {
        var total = 0.0
        var into = 0.0
        val f = doubleArrayOf(1.0 / 6, 0.5, 5.0 / 6)
        for (s in p.solids) {
            val w = max(volume(s), area(s) * 0.01) / 27
            for (i in f) for (j in f) for (k in f) {
                val pt = Vector3d(s.origin).fma(i, s.a).fma(j, s.b).fma(k, s.c)
                total += w
                if (boxes.any { b -> pt.x > b.min.x + 0.02 && pt.x < b.max.x - 0.02 && pt.y > b.min.y + 0.02 && pt.y < b.max.y - 0.02 && pt.z > b.min.z + 0.02 && pt.z < b.max.z - 0.02 }) into += w
            }
        }
        return if (total <= 0) 0.0 else into / total
    }

    private fun away(c: Vector3d, b: com.sk89q.worldedit.math.BlockVector3): String {
        val dx = c.x - (b.x() + 0.5)
        val dy = c.y - (b.y() + 0.5)
        val dz = c.z - (b.z() + 0.5)
        return when {
            abs(dy) > abs(dx) && abs(dy) > abs(dz) -> if (dy > 0) "up" else "down"
            abs(dx) >= abs(dz) -> if (dx > 0) "east" else "west"
            else -> if (dz > 0) "south" else "north"
        }
    }

    /**
     * A frame framing nothing: [p] flat against a wall along x or z, its middle empty (no element of its own there:
     * a ring, a bracket, a picture frame) and nothing else in it, block or piece.
     */
    private fun frame(grid: Grid, p: Scene.Piece, index: Index, blocking: (Int, Int, Int) -> Boolean): Issue? {
        val s = p.size
        // The thin axis: x (0) or z (2), the frame's face then along the other and y.
        val axis = if (s.x < s.z) 0 else 2
        val thin = if (axis == 0) s.x else s.z
        val wide = if (axis == 0) s.z else s.x
        if (wide < 0.6 || s.y < 0.6 || thin > 0.35 * min(wide, s.y)) return null
        val own = p.solids.map { RaySolid(it) }
        val others = index.near(Vector3d(p.min).sub(0.3, 0.3, 0.3), Vector3d(p.max).add(0.3, 0.3, 0.3)).map { index.pieces[it] }.filter { it !== p }
            .flatMap { o -> o.solids.map { RaySolid(it) } }
        val dir = if (axis == 0) Vector3d(1.0, 0.0, 0.0) else Vector3d(0.0, 0.0, 1.0)
        var covered = 0
        var content = 0
        var rays = 0
        var wall = 0
        for (i in 0..4) for (j in 0..4) {
            val u = 0.3 + 0.4 * i / 4
            val v = 0.3 + 0.4 * j / 4
            val y = p.min.y + s.y * v
            val start = if (axis == 0) Vector3d(p.min.x - 0.3, y, p.min.z + s.z * u) else Vector3d(p.min.x + s.x * u, y, p.min.z - 0.3)
            val length = thin + 0.6
            rays++
            if (own.any { it.hit(start, dir, length) != null }) covered++
            if (others.any { it.hit(start, dir, length) != null }) content++
            // A block inside the frame's own slab is content; one just behind either face is its wall.
            val bx = floor(start.x).toInt(); val bz = floor(start.z).toInt(); val by = floor(y).toInt()
            val (lo, hi) = if (axis == 0) floor(p.min.x).toInt() to floor(p.max.x - 1e-6).toInt() else floor(p.min.z).toInt() to floor(p.max.z - 1e-6).toInt()
            val c = if (axis == 0) (p.min.x + p.max.x) / 2 else (p.min.z + p.max.z) / 2
            for (k in lo..hi) {
                val x = if (axis == 0) k else bx
                val z = if (axis == 0) bz else k
                val kc = k + 0.5
                if (blocking(x, by, z) && abs(kc - c) < thin / 2) content++
            }
            val before = floor((if (axis == 0) p.min.x else p.min.z) - 0.2).toInt()
            val after = floor((if (axis == 0) p.max.x else p.max.z) + 0.2).toInt()
            if (blocking(if (axis == 0) before else bx, by, if (axis == 0) bz else before) || blocking(if (axis == 0) after else bx, by, if (axis == 0) bz else after)) wall++
        }
        if (covered > rays / 10 || content > 0 || wall < rays / 2) return null
        val c = p.center
        return Issue(
            "sunk", Severity.WARNING, floor(c.x).toInt(), floor(c.y).toInt(), floor(c.z).toInt(),
            "${p.label} (${"%.1f".format(wide)} x ${"%.1f".format(s.y)}) frames nothing: its middle is empty and only the wall shows through it",
            "an orphan frame or bracket of a board moved or removed: delete it or put back what it framed", 3.0,
        )
    }

    // ---- Floating -------------------------------------------------------------------------------------------------

    /**
     * Pieces held by nothing: displays, furniture and ModelEngine models that touch no block and no other piece
     * touching one, with nothing within [gap] under them. Left out: texts, tiny and huge pieces, plugin parts not
     * saved, pieces tagged [FLOAT_TAGS] or whose `what` matches [allow].
     */
    fun floating(grid: Grid, pieces: List<Scene.Piece>, furniture: List<Furniture.Placed>, issues: MutableList<Issue>, gap: Double = 0.5, allow: List<String> = emptyList()) {
        val own = HashMap<String, Set<Long>>()
        furniture.forEach { f -> f.entity?.let { e -> own[e.toString()] = f.cells.map { Checks.cellKey(it.x(), it.y(), it.z()) }.toSet() } }
        val touch = 0.12
        val candidates = pieces.indices.filter { i ->
            val p = pieces[i]
            // Only what the blocks read reach round (pieces are read a little past them).
            val c = p.center
            p.kind != Scene.Kind.TEXT && p.saved && max(p.size.x, max(p.size.y, p.size.z)) in 0.2..HUGE &&
                grid.inside(floor(c.x).toInt() - 1, floor(c.y).toInt(), floor(c.z).toInt() - 1) && grid.inside(floor(c.x).toInt() + 1, floor(c.y).toInt(), floor(c.z).toInt() + 1)
        }
        val index = Index(pieces.filter { it.kind != Scene.Kind.TEXT })
        val position = HashMap<Scene.Piece, Int>()
        index.pieces.forEachIndexed { i, p -> position[p] = i }
        // Each piece: held by blocks, and the pieces it touches.
        val held = BooleanArray(index.pieces.size)
        val parent = IntArray(index.pieces.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in index.pieces.indices) {
            val p = index.pieces[i]
            val mine = own[p.key].orEmpty()
            val boxes = p.solids.map { s -> Vector3d(s.min).sub(touch, touch + gap, touch) to Vector3d(s.max).add(touch, touch, touch) }
            outer@ for ((lo, hi) in boxes) {
                for (x in floor(lo.x).toInt()..floor(hi.x).toInt()) for (y in floor(lo.y).toInt()..floor(hi.y).toInt()) for (z in floor(lo.z).toInt()..floor(hi.z).toInt()) {
                    if (!grid.inside(x, y, z) || Checks.cellKey(x, y, z) in mine) continue
                    val m = grid.type(x, y, z)
                    // Water's surface holds what floats on it (a boat, a buoy); air and the water under it don't.
                    if (m.isAir || (Blocks.isLiquid(m) && Blocks.isLiquid(grid.type(x, y + 1, z)))) continue
                    val shape = grid.shape(x, y, z).boxes.ifEmpty { if (Blocks.isLiquid(m) || shown(grid, x, y, z)) listOf(org.bukkit.util.BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)) else emptyList() }
                    if (shape.any { b -> x + b.minX < hi.x && x + b.maxX > lo.x && y + b.minY < hi.y && y + b.maxY > lo.y && z + b.minZ < hi.z && z + b.maxZ > lo.z }) {
                        held[i] = true
                        break@outer
                    }
                }
            }
            for ((lo, hi) in boxes) for (j in index.near(lo, hi)) {
                if (j == i || root(j) == root(i)) continue
                if (index.pieces[j].solids.any { o -> o.min.x < hi.x && o.max.x > lo.x && o.min.y < hi.y && o.max.y > lo.y && o.min.z < hi.z && o.max.z > lo.z }) parent[root(i)] = root(j)
            }
        }
        val heldGroups = index.pieces.indices.filter { held[it] }.map { root(it) }.toSet()
        val reported = HashSet<Int>()
        for (ci in candidates) {
            val p = pieces[ci]
            val i = position[p] ?: continue
            val r = root(i)
            if (r in heldGroups || r in reported) continue
            val group = index.pieces.indices.filter { root(it) == r }.map { index.pieces[it] }
            if (group.any { g -> g.tags.any { it in FLOAT_TAGS } || Scene.matches(g.what, allow) }) continue
            reported += r
            val big = group.maxByOrNull { it.size.x * it.size.y * it.size.z }!!
            val c = big.center
            val bottom = group.minOf { it.min.y }
            // The floor under its middle.
            var floorY: Double? = null
            val bx = floor(c.x).toInt(); val bz = floor(c.z).toInt()
            for (y in floor(bottom).toInt() downTo floor(bottom).toInt() - 48) {
                val top = grid.shape(bx, y, bz).boxes.maxOfOrNull { it.maxY }?.let { y + it } ?: continue
                if (top <= bottom + 0.01) { floorY = top; break }
            }
            val drop = floorY?.let { bottom - it }
            val size = max(big.size.x, max(big.size.y, big.size.z))
            issues += Issue(
                "floating_models", if (size >= 1.0 && (drop == null || drop >= 1.0)) Severity.ERROR else Severity.WARNING,
                floor(c.x).toInt(), floor(c.y).toInt(), floor(c.z).toInt(),
                "${big.label}${if (group.size > 1) " (with ${group.size - 1} piece${if (group.size == 2) "" else "s"} touching it)" else ""} floats: " +
                    "nothing holds it, nothing within $gap under it" + (drop?.let { ", the floor ${"%.1f".format(it)} below (y ${"%.1f".format(floorY)})" } ?: ", no floor under it"),
                "stand it on something (a plinth, a stand, a projector), hang it (a chain, a bracket into the wall), or lower it; " +
                    "meant to fly: tag it `floats` or pass allow_floating: [\"${big.what}\"]",
                size * 2 + (drop ?: 4.0),
            )
        }
    }
}

/** A [Solid] ready for rays: its inverse edges (a plane gets a hair of thickness). */
class RaySolid(val solid: Solid) {
    private val origin: Vector3d
    private val inverse: Matrix3d?

    init {
        val edges = arrayOf(Vector3d(solid.a), Vector3d(solid.b), Vector3d(solid.c))
        var o = Vector3d(solid.origin)
        val shortest = edges.indices.minByOrNull { edges[it].length() }!!
        if (edges[shortest].length() < 1e-4) {
            val others = edges.indices.filter { it != shortest }
            val n = Vector3d(edges[others[0]]).cross(edges[others[1]])
            if (n.length() > 1e-12) {
                n.normalize(0.04)
                edges[shortest] = n
                o = Vector3d(o).fma(-0.5, n)
            }
        }
        origin = o
        val m = Matrix3d(edges[0], edges[1], edges[2])
        inverse = if (abs(m.determinant()) < 1e-12) null else m.invert()
    }

    /** Where the ray from [from] along [dir] (any length) enters it, in units of [dir], up to [max]; null when it misses. */
    fun hit(from: Vector3d, dir: Vector3d, max: Double): Double? {
        val inv = inverse ?: return null
        val o = inv.transform(Vector3d(from).sub(origin))
        val d = inv.transform(Vector3d(dir))
        var t0 = 0.0
        var t1 = max
        for (k in 0..2) {
            val ok = o[k]
            val dk = d[k]
            if (abs(dk) < 1e-12) {
                if (ok < 0 || ok > 1) return null
                continue
            }
            var a = -ok / dk
            var b = (1 - ok) / dk
            if (a > b) { val t = a; a = b; b = t }
            t0 = kotlin.math.max(t0, a)
            t1 = kotlin.math.min(t1, b)
            if (t0 > t1) return null
        }
        return t0
    }
}
