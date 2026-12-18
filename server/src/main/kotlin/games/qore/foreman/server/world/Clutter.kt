package games.qore.foreman.server.world

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The `clutter` check: furniture placed without a pattern. The same piece placed twice on one spot; pieces of one
 * family (the same id, or ids that differ by a variant: `bench`, `bench_oak`, `park_bench`; seats, or used pieces with a
 * front) close together and turned to each other at random (one in front of the other facing the same way, side by side facing opposite ways, at an angle
 * neither looking at a common point nor away from one), as a heap; and seats whose sitter's legs go into a wall or a
 * tall piece. Rows, facing pairs, back-to-back pairs, rings around a focus and grids (axis-aligned) are patterns. Plain
 * values: [Piece] is what it needs of each piece.
 */
object Clutter {
    /** A floor piece with its model's centre ([cx], [cz]) and whether it has a front players use ([faced]: a seat, a used piece unlike front to back). */
    class Piece(val f: Furniture.Placed, val cx: Double, val cz: Double, val faced: Boolean)

    class Finding(val at: Furniture.Placed, val error: Boolean, val text: String, val hint: String, val weight: Double)

    private val VARIANTS = setOf("left", "right", "small", "large", "big", "tall", "short", "wide", "narrow", "old", "new", "a", "b", "c")

    private fun tokens(id: String) = id.substringAfter(':').substringAfterLast('/').split('_').filter { it.isNotEmpty() }

    /** Whether [a] and [b] are the same kind of piece: one is the other with a variant, or they share their noun. */
    fun family(a: String, b: String): Boolean {
        if (a == b) return true
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return false
        val sa = ta.joinToString("_")
        val sb = tb.joinToString("_")
        if (sa.startsWith(sb + "_") || sb.startsWith(sa + "_")) return true
        val na = ta.last()
        val nb = tb.last()
        if (na == nb && na.length >= 4 && na !in VARIANTS && na.any { !it.isDigit() }) return true
        return ta.size >= 3 && tb.size >= 3 && ta.dropLast(1) == tb.dropLast(1)
    }

    /** The way the front of a piece placed with [yaw] looks: x east, z south (yaw 0 = north, 90 = east). */
    fun front(yaw: Float): Pair<Double, Double> = Math.toRadians(yaw.toDouble()).let { sin(it) to -cos(it) }

    private fun aligned(yaw: Float) = Math.floorMod(Math.round(yaw), 90).let { it <= 3 || it >= 87 }

    /** Why [a] and [b] (a front each) look placed without a pattern, null when they form one. */
    fun unrelated(a: Piece, b: Piece): String? {
        val dx = b.cx - a.cx
        val dz = b.cz - a.cz
        val d = hypot(dx, dz)
        if (d < 1e-6) return null
        val ox = dx / d
        val oz = dz / d
        val (fax, faz) = front(a.f.yaw)
        val (fbx, fbz) = front(b.f.yaw)
        val angle = Math.toDegrees(acos((fax * fbx + faz * fbz).coerceIn(-1.0, 1.0)))
        val da = fax * ox + faz * oz
        val db = -(fbx * ox + fbz * oz)
        // A grid (rows of seats in a hall): turned to the axes, one behind the other along an axis.
        val grid = aligned(a.f.yaw) && aligned(b.f.yaw) && (abs(ox) < 0.15 || abs(oz) < 0.15)
        return when {
            // Turned alike to the degree, a step aside: a staggered layout (a cafe terrace).
            angle <= 25 -> if (abs(da) <= 0.5 || grid || (angle <= 2 && d * kotlin.math.sqrt(1 - da * da) >= 1.0)) null
            else "one stands ${"%.1f".format(d)} ${if (da > 0) "in front of" else "behind"} the other, facing ${if (angle <= 2) "the same way" else "almost the same way, ${angle.toInt()}° apart"}"
            angle >= 155 -> if ((da > 0.5 && db > 0.5) || (da < -0.5 && db < -0.5) || grid) null else "side by side facing opposite ways"
            else -> {
                // Rays from both fronts meet in front of both (a focus) or behind both (backs to a centre).
                val det = fax * (-fbz) - faz * (-fbx)
                if (abs(det) < 1e-6) return "turned ${angle.toInt()}° to each other"
                val t = (dx * (-fbz) - dz * (-fbx)) / det
                val s = (fax * dz - faz * dx) / det
                if ((t > 0.3 && s > 0.3 && t <= 6 && s <= 6) || (t < -0.3 && s < -0.3 && t >= -6 && s >= -6)) null
                else "turned ${angle.toInt()}° to each other, looking at nothing in common"
            }
        }
    }

    /**
     * The findings among [pieces] within [near] blocks of each other; [blocked] says what is in the cell at [x], [y],
     * [z] a sitter's legs can't go into (a wall, a tall piece), null when they can (the floor, a table).
     */
    fun check(pieces: List<Piece>, near: Double = 4.5, blocked: ((Int, Int, Int) -> String?)? = null): List<Finding> {
        val out = ArrayList<Finding>()
        val twice = HashSet<Piece>()
        for (i in pieces.indices) for (j in i + 1 until pieces.size) {
            val a = pieces[i]; val b = pieces[j]
            if (a.f.id != b.f.id || a.f.y != b.f.y || hypot(a.cx - b.cx, a.cz - b.cz) > 0.6 || b in twice) continue
            twice += b
            out += Finding(b.f, true, "${b.f.id} is placed twice on one spot (with the one at [${a.f.x}, ${a.f.y}, ${a.f.z}])", "remove one of them", 10.0)
        }
        // Heaps: pieces of a family near each other and turned at random, as groups.
        val faced = pieces.filter { it.faced && it !in twice && (it.f.surfaces.isEmpty() || "floor" in it.f.surfaces) }
        val parent = IntArray(faced.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; return r }
        val reasons = HashMap<Int, String>()
        for (i in faced.indices) for (j in i + 1 until faced.size) {
            val a = faced[i]; val b = faced[j]
            if (abs(a.f.y - b.f.y) > 1 || hypot(a.cx - b.cx, a.cz - b.cz) > near || !family(a.f.id, b.f.id)) continue
            if ("corner" in a.f.id || "corner" in b.f.id) continue
            val why = unrelated(a, b) ?: continue
            val ra = root(i); val rb = root(j)
            if (ra != rb) parent[ra] = rb
            reasons.putIfAbsent(i, "${a.f.id} [${a.f.x}, ${a.f.y}, ${a.f.z}] and [${b.f.x}, ${b.f.y}, ${b.f.z}]: $why")
        }
        val heaps = faced.indices.filter { i -> faced.indices.any { j -> j != i && root(j) == root(i) } }.groupBy { root(it) }.values
        for (heap in heaps) {
            val members = heap.map { faced[it] }
            val first = members.first().f
            val why = heap.firstNotNullOfOrNull { reasons[it] } ?: ""
            out += Finding(
                first, members.size >= 3,
                "${members.size} ${members.map { it.f.id }.distinct().joinToString("/")} heaped within ${"%.0f".format(spread(members))} blocks at random angles: " +
                    members.joinToString(" ") { "[${it.f.x}, ${it.f.y}, ${it.f.z}] yaw ${it.f.yaw.toInt()}" } + " ($why)",
                "keep the one that has a reason to be there, or line them up (a row, a pair facing each other, a ring around a focus)",
                members.size * 3.0,
            )
        }
        if (blocked != null) for (p in pieces) {
            if (!p.f.seat || p.f.seatOffsets.isEmpty()) continue
            val (fx, fz) = front(p.f.yaw)
            for (seat in seatPositions(p.f)) {
                val lx = kotlin.math.floor(seat[0] + fx * 0.8).toInt()
                val lz = kotlin.math.floor(seat[2] + fz * 0.8).toInt()
                if (p.f.cells.any { it.x() == lx && it.z() == lz }) continue
                val what = blocked(lx, p.f.y, lz) ?: continue
                out += Finding(p.f, true, "${p.f.id}'s seat at [%.1f, %.1f] faces $what at [$lx, ${p.f.y}, $lz]: no room for the sitter's legs".format(seat[0], seat[2]),
                    "turn it to face the open floor or move it a block out", 4.0)
                break
            }
        }
        return out
    }

    private fun spread(members: List<Piece>): Double {
        var best = 0.0
        for (a in members) for (b in members) best = maxOf(best, hypot(a.cx - b.cx, a.cz - b.cz))
        return best
    }

    /** Where [f]'s seats are in the world (x, y, z): its seat offsets turned with its cells, from its root block's centre. */
    fun seatPositions(f: Furniture.Placed): List<DoubleArray> {
        val step = if (f.rotations >= 8) 45.0 else 90.0
        val a = Math.toRadians(Math.round(f.yaw / step) * step)
        val c = cos(a)
        val s = sin(a)
        return f.seatOffsets.map { o -> doubleArrayOf(f.x + 0.5 + o[0] * c - o[2] * s, f.y + o[1], f.z + 0.5 + o[0] * s + o[2] * c) }
    }
}
