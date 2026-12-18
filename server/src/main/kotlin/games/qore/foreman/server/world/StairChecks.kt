package games.qore.foreman.server.world

/**
 * The `stairs` check: staircases (bottom stairs blocks chained one up and one forward, side by side when wide) and
 * ladders, read as a player climbing them. Finds a first step too high above the floor in front of it (stairs nobody
 * can reach: up to 3 blocks, higher it's an eave), and on stairs climbed from their bottom a top that climbs into a
 * wall, under a ceiling or into mid-air (a warning when players can step down off its side), and steps without 1.8
 * blocks of headroom; a ladder whose top leads to no floor. Winding stairs turn onto their next step; staircases
 * nobody reaches nor starts near a reached floor (roofs, cornices) are left alone. Plain values: [Site] is what it needs of the world.
 */
object StairChecks {
    /** A bottom stairs block at [x], [y], [z] climbing toward ([dx], [dz]) (its facing). */
    class Stair(val x: Int, val y: Int, val z: Int, val dx: Int, val dz: Int)

    /** A ladder column from [y0] up to [y1] at [x], [z], against the block at ([x] - [dx], [z] - [dz]). */
    class Ladder(val x: Int, val z: Int, val y0: Int, val y1: Int, val dx: Int, val dz: Int)

    /** A spot players stand on: feet [y], [floor] height, [reached] from the start. */
    class Spot(val y: Int, val floor: Double, val reached: Boolean)

    interface Site {
        /** The spots of column ([x], [z]). */
        fun spots(x: Int, z: Int): List<Spot>

        /** Blocks a player at this cell: collision over most of the cell's height. */
        fun wall(x: Int, y: Int, z: Int): Boolean

        /** The block under the cell has a top to stand on (a floor at about [y]). */
        fun support(x: Int, y: Int, z: Int): Boolean
    }

    class Finding(val x: Int, val y: Int, val z: Int, val error: Boolean, val text: String, val hint: String, val weight: Double)

    private fun key(x: Int, y: Int, z: Int) = Checks.cellKey(x, y, z)
    private fun at(x: Int, y: Int, z: Int) = "[$x, $y, $z]"
    private fun f1(d: Double) = "%.1f".format(d)
    private fun dir(dx: Int, dz: Int) = when { dx > 0 -> "east"; dx < 0 -> "west"; dz > 0 -> "south"; else -> "north" }

    /** The findings of [stairs] and [ladders] in [site]. */
    fun check(site: Site, stairs: List<Stair>, ladders: List<Ladder> = emptyList()): List<Finding> {
        val byKey = HashMap<Long, Stair>()
        // Only steps: a stairs block under another block is part of a wall or a roof.
        stairs.filter { !site.wall(it.x, it.y + 1, it.z) }.forEach { byKey[key(it.x, it.y, it.z)] = it }
        fun stair(x: Int, y: Int, z: Int) = byKey[key(x, y, z)]
        fun next(s: Stair) = stair(s.x + s.dx, s.y + 1, s.z + s.dz)?.takeIf { it.dx == s.dx && it.dz == s.dz }
        fun prev(s: Stair) = stair(s.x - s.dx, s.y - 1, s.z - s.dz)?.takeIf { it.dx == s.dx && it.dz == s.dz }
        // Staircases: steps chained up and forward, or side by side at one level facing the same way.
        val parent = HashMap<Long, Long>()
        fun root(k: Long): Long {
            var r = k
            while (parent[r] != null && parent[r] != r) r = parent[r]!!
            return r
        }
        fun join(a: Stair, b: Stair) {
            val ra = root(key(a.x, a.y, a.z)); val rb = root(key(b.x, b.y, b.z))
            if (ra != rb) parent[ra] = rb
        }
        for (s in byKey.values) {
            parent.putIfAbsent(key(s.x, s.y, s.z), key(s.x, s.y, s.z))
            next(s)?.let { join(s, it) }
            stair(s.x + s.dz, s.y, s.z + s.dx)?.takeIf { it.dx == s.dx && it.dz == s.dz }?.let { join(s, it) }
        }
        val out = ArrayList<Finding>()
        for (flight in byKey.values.groupBy { root(key(it.x, it.y, it.z)) }.values) {
            val levels = flight.map { it.y }.distinct().size
            if (levels < 2) continue
            stairs(site, flight, ::next, ::prev, ::stair, levels)?.let { out += it }
        }
        for (l in ladders) ladder(site, l)?.let { out += it }
        return out
    }

    private fun stairs(site: Site, flight: List<Stair>, next: (Stair) -> Stair?, prev: (Stair) -> Stair?, stair: (Int, Int, Int) -> Stair?, levels: Int): Finding? {
        val own = flight.map { key(it.x, it.y, it.z) }.toSet()
        fun spotOn(s: Stair) = site.spots(s.x, s.z).firstOrNull { it.y == s.y + 1 }
        fun spots(x: Int, z: Int, lo: Double, hi: Double, skipY: Int) =
            if (key(x, skipY, z) in own) emptyList() else site.spots(x, z).filter { it.floor in lo..hi }
        var reached = flight.any { spotOn(it)?.reached == true }

        // Bottom: a floor in front of the first step (or beside it), up to a 1-block jump onto its front half.
        val b = flight.filter { prev(it) == null }.minBy { it.y }
        var bottomOk = false
        var floorBelow: Spot? = null
        var landing: Triple<Int, Int, Spot>? = null
        for (s in flight.filter { prev(it) == null }) {
            val y = s.y.toDouble()
            val entry = listOf(-s.dx to -s.dz, s.dz to s.dx, -s.dz to -s.dx).flatMap { (dx, dz) ->
                spots(s.x + dx, s.z + dz, y - 0.55, y + 0.55, s.y).map { Triple(s.x + dx, s.z + dz, it) }
            }
            if (entry.isNotEmpty()) {
                bottomOk = true
                if (entry.any { it.third.reached }) reached = true
                if (landing == null) landing = entry.first()
            } else if (s === b) floorBelow = site.spots(s.x - s.dx, s.z - s.dz).filter { it.floor < y - 0.55 }.maxByOrNull { it.floor }
        }
        // Top: a landing ahead or beside the last step at its level, or the next step of a winding stair.
        var topOk = false
        var top: Triple<Stair, String, Spot?>? = null
        for (s in flight.filter { next(it) == null }) {
            val y = s.y + 1.0
            val sides = listOf(s.dx to s.dz, s.dz to s.dx, -s.dz to -s.dx)
            val exit = sides.flatMap { (dx, dz) -> spots(s.x + dx, s.z + dz, y - 0.05, y + 0.6, s.y) }
            val turn = sides.any { (dx, dz) -> stair(s.x + dx, s.y + 1, s.z + dz)?.let { t -> !(t.dx == -dx && t.dz == -dz) } == true }
            if (exit.isNotEmpty() || turn) {
                topOk = true
                if (exit.any { it.reached }) reached = true
                continue
            }
            val ax = s.x + s.dx; val az = s.z + s.dz
            // Stepping down off its side instead.
            val down = sides.drop(1).flatMap { (dx, dz) -> spots(s.x + dx, s.z + dz, y - 1.05, y - 0.05, s.y) }.firstOrNull()
            top = Triple(s, when {
                site.wall(ax, s.y + 1, az) || site.wall(ax, s.y + 2, az) -> "wall"
                site.support(ax, s.y + 1, az) -> "ceiling"
                else -> "air"
            }, down)
        }
        val nearFloor = floorBelow?.takeIf { b.y - it.floor <= 3.05 }
        // Unreached stairs from a landing of their own: the reached floor a few blocks under that landing.
        val under = if (reached || !bottomOk) null else landing?.let { (lx, lz, l) ->
            var best: Triple<Int, Int, Spot>? = null
            for (dx in -2..2) for (dz in -2..2) for (o in site.spots(lx + dx, lz + dz)) {
                // Higher than a jump: a smaller difference that doesn't join them is a wall's doing (the reach check's).
                if (o.reached && l.floor - o.floor in 1.3..3.05 && (best == null || o.floor > best.third.floor)) best = Triple(lx + dx, lz + dz, o)
            }
            best
        }
        if (!reached && nearFloor?.reached != true && under == null) return null

        val problems = ArrayList<String>()
        val hints = ArrayList<String>()
        var where: Triple<Int, Int, Int>? = null
        var error = false
        fun problem(x: Int, y: Int, z: Int, bad: Boolean, text: String, hint: String) {
            if (where == null) where = Triple(x, y, z)
            problems += text
            hints += hint
            if (bad) error = true
        }
        val name = "Stairs ($levels steps${if (flight.size > levels) ", ${(flight.size + levels - 1) / levels} wide" else ""}, from ${at(b.x, b.y, b.z)} up ${dir(b.dx, b.dz)})"
        val front = b.x - b.dx to b.z - b.dz
        // A first step far over the floor is an eave or a cornice (a roof's stairs), not a missing step.
        if (!bottomOk && nearFloor != null) {
            val rise = b.y - nearFloor.floor
            problem(
                b.x, b.y, b.z, true,
                (if (reached) "" else "nobody can reach them: ") + "the first step starts ${f1(rise)} above the floor at ${at(front.first, nearFloor.y, front.second)}",
                "add ${Math.round(rise)} step(s) down to the floor at ${at(front.first, nearFloor.y, front.second)}",
            )
        }
        if (under != null) landing?.let { (lx, lz, l) ->
            val (ux, uz, u) = under
            problem(
                b.x, b.y, b.z, true, "nobody can reach them: their landing at ${at(lx, l.y, lz)} is ${f1(l.floor - u.floor)} above the floor players reach at ${at(ux, u.y, uz)}",
                "add steps from ${at(ux, u.y, uz)} up to the landing, or lower the landing",
            )
        }
        // A top problem matters on stairs players climb from their bottom.
        if (bottomOk && !topOk && under == null) top?.let { (s, what, down) ->
            val ax = s.x + s.dx; val az = s.z + s.dz
            val aside = down?.let { " (players step down sideways)" } ?: ""
            when (what) {
                "wall" -> problem(s.x, s.y, s.z, down == null, "they climb into a wall at the top (${at(ax, s.y + 1, az)}): no landing after the last step$aside", "open the wall, add a landing at the top, or end the flight a step lower")
                "ceiling" -> problem(s.x, s.y, s.z, down == null, "no 1.8-block headroom where the last step leads (${at(ax, s.y + 1, az)})$aside", "raise the ceiling over the landing or move the stairs")
                else -> {
                    val drop = site.spots(ax, az).filter { it.floor < s.y + 1 }.maxByOrNull { it.floor }
                    problem(
                        s.x, s.y, s.z, true, "they end in mid-air at the top (${at(ax, s.y + 1, az)})" + (drop?.let { ": a drop of ${f1(s.y + 1 - it.floor)} after the last step" } ?: ": nothing after the last step"),
                        "add a landing at the top or the floor it should lead to",
                    )
                }
            }
        }
        val low = flight.filter { spotOn(it) == null }
        if (bottomOk && under == null && low.isNotEmpty()) {
            val s = low.minBy { it.y }
            problem(s.x, s.y, s.z, true, "${low.size} step${if (low.size == 1) " has" else "s have"} less than 1.8 blocks of headroom (first at ${at(s.x, s.y + 1, s.z)})", "raise the ceiling over the stairs")
        }
        if (problems.isEmpty()) return null
        val (x, y, z) = where!!
        return Finding(x, y, z, error, "$name: " + problems.joinToString("; "), hints.joinToString("; "), flight.size * (if (reached) 2.0 else 1.0))
    }

    private fun ladder(site: Site, l: Ladder): Finding? {
        val climbed = (l.y0..l.y1).any { y -> site.spots(l.x, l.z).any { it.y == y && it.reached } }
        if (!climbed) return null
        val top = l.y1 + 1.0
        val exits = listOf(-l.dx to -l.dz, 0 to 0, l.dx to l.dz, l.dz to l.dx, -l.dz to -l.dx).flatMap { (dx, dz) ->
            site.spots(l.x + dx, l.z + dz).filter { it.floor in top - 0.05..top + 1.05 && (dx != 0 || dz != 0 || it.y > l.y1) }
        }
        if (exits.isNotEmpty()) return null
        return Finding(
            l.x, l.y1, l.z, true, "Ladder (${l.y1 - l.y0 + 1} high, ${at(l.x, l.y0, l.z)} up to y=${l.y1}) leads nowhere at the top: no floor to step onto at y=${l.y1 + 1}",
            "make the ladder reach the floor above, or open its top", (l.y1 - l.y0 + 1).toDouble(),
        )
    }
}
