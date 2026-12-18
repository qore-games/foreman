package games.qore.foreman.server.world

/**
 * The `obstruction` check's geometry: on the walkable spots players reach, the ways furniture and posts make narrower
 * than a width players need. Across each spot, along x and along z, it measures the free width as it is and as it
 * would be without the movable things (furniture, free-standing posts and bollards): where the first is under the
 * width and the second over it, on a spot players walk along (free on both sides the other way), and the free way just
 * past what was crossed is under the width too (no side to pass it by), what was crossed narrows the way. Plain values:
 * [Site] is what it needs of the world.
 */
object Passages {
    interface Site {
        /** The floor of a reached spot of column ([x], [z]) within a step (0.6) of [floor], else null. */
        fun level(x: Int, z: Int, floor: Double): Double?

        /** What movable thing stands in column ([x], [z]) where a player on [floor] would be, with a floor under it: its id. */
        fun obstacle(x: Int, z: Int, floor: Double): String?
    }

    /**
     * A walkable spot ([x], [z], [floor]) the [obstacles] narrow to [actual] blocks across [alongX] (or z), [ideal]
     * without them, [past] the widest free way just past them.
     */
    class Pinch(val x: Int, val z: Int, val floor: Double, val alongX: Boolean, val actual: Int, val ideal: Int, val obstacles: Set<String>, val past: Int)

    /** How far the way runs from ([x], [z]) toward ([dx], [dz]), up to [cap]: free spots, then through obstacles when [crossed] is given. */
    private class Run(val free: Int, val total: Int, val past: Int, val row: Boolean = false)

    private fun run(site: Site, x: Int, z: Int, floor: Double, dx: Int, dz: Int, cap: Int, crossed: MutableSet<String>?): Run {
        var f = floor
        var k = 0
        var free = -1
        var past = 0
        var through = false
        while (k < cap) {
            val nx = x + dx * (k + 1)
            val nz = z + dz * (k + 1)
            val l = site.level(nx, nz, f)
            if (l != null) {
                f = l; k++
                if (through) past++
                continue
            }
            if (free < 0) free = k
            if (crossed == null) break
            val o = site.obstacle(nx, nz, f)
            // Past one movable thing, the next one: posts in a row (a rope line, a fence of bollards).
            if (past > 0) return Run(free, k, past, o != null)
            if (o == null) break
            crossed.add(o)
            through = true
            k++
        }
        return Run(if (free < 0) k else free, k, past)
    }

    /**
     * The free way on both sides of a post at ([x], [z]) across x or z, when both are walkable, the way runs on past it
     * and it is [max] wide at most in all (a road, not a square): the post stands in it rather than at its edge.
     */
    fun inWay(site: Site, x: Int, z: Int, floor: Double, max: Int): Pair<Int, Int>? {
        for (alongX in listOf(true, false)) {
            val dx = if (alongX) 1 else 0
            val dz = 1 - dx
            val a = run(site, x, z, floor, dx, dz, max + 1, null).free
            val b = run(site, x, z, floor, -dx, -dz, max + 1, null).free
            if (a == 0 || b == 0 || a + b + 1 > max) continue
            if (site.level(x + dz, z + dx, floor) == null && site.level(x - dz, z - dx, floor) == null) continue
            // Another post where the way stops: a row of them (a rope line), not one in the road.
            if (site.obstacle(x + dx * (a + 1), z + dz * (a + 1), floor) != null || site.obstacle(x - dx * (b + 1), z - dz * (b + 1), floor) != null) continue
            return a to b
        }
        return null
    }

    /** The pinches at [spots] (x, z, floor of reached spots) for a way [width] blocks wide. */
    fun pinches(site: Site, spots: List<Triple<Int, Int, Double>>, width: Int): List<Pinch> {
        val out = ArrayList<Pinch>()
        val cap = width + 2
        for ((x, z, floor) in spots) for (alongX in listOf(true, false)) {
            val dx = if (alongX) 1 else 0
            val dz = if (alongX) 0 else 1
            val a = run(site, x, z, floor, dx, dz, cap, null)
            val b = run(site, x, z, floor, -dx, -dz, cap, null)
            val actual = 1 + a.free + b.free
            if (actual >= width) continue
            // Walked along: free on both sides the other way.
            if (site.level(x + dz, z + dx, floor) == null || site.level(x - dz, z - dx, floor) == null) continue
            val crossed = LinkedHashSet<String>()
            val ra = run(site, x, z, floor, dx, dz, cap, crossed)
            val rb = run(site, x, z, floor, -dx, -dz, cap, crossed)
            val ideal = 1 + ra.total + rb.total
            // Players pass it by on its other side when the way there is wide enough.
            val past = maxOf(ra.past, rb.past)
            if (crossed.isEmpty() || ideal < width + 1 || past >= width || ra.row || rb.row) continue
            out += Pinch(x, z, floor, alongX, actual, ideal, crossed, past)
        }
        return out
    }

    /**
     * The share of a cell's floor plan ([x0], [y0], [z0] to + 1) that [solids]' bounds cover anywhere in its height, 0 to 1:
     * what a player walking into the cell would meet (a bench's seat covers much of it, a pole little).
     */
    fun cover(solids: List<Solid>, x0: Int, y0: Int, z0: Int, from: Double = 0.05, to: Double = 0.95): Double {
        val lo = org.joml.Vector3d(x0.toDouble(), y0 + from, z0.toDouble())
        val hi = org.joml.Vector3d(x0 + 1.0, y0 + to, z0 + 1.0)
        val near = solids.filter { it.near(lo, hi) }
        if (near.isEmpty()) return 0.0
        var n = 0
        for (i in 0 until 8) for (k in 0 until 8) {
            val px = x0 + (i + 0.5) / 8
            val pz = z0 + (k + 0.5) / 8
            if (near.any { px >= it.min.x && px <= it.max.x && pz >= it.min.z && pz <= it.max.z }) n++
        }
        return n / 64.0
    }
}
