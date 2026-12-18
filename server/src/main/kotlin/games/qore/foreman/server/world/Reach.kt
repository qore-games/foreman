package games.qore.foreman.server.world

import kotlin.math.abs
import kotlin.math.max

/**
 * The reachability sweep (`reach`): the spots players stand on as a [Graph] (one [Walk], or the [Walk]s of tiles stitched
 * over a whole map) flooded from where they start, with walks, steps up to 0.6, stairs, 1-block jumps and drops up to
 * a limit. Finds the walkable places nobody reaches (their size, how far above the nearest reached floor they start,
 * what in them says players are meant to go there), the traps players reach but can't leave without a double jump, and
 * the platforms reached only by jumping a 1-block step. Plain values: no world access.
 */
object Reach {
    const val COVERED = 1
    const val NATURAL = 2
    const val LEAVES = 4
    const val STAIRS = 8
    const val CLIMB = 16
    const val WATER = 32

    /** Next to something players use: a door, a container, interactive furniture. */
    const val USED = 64

    /** Under the natural surface of its column: an air pocket in the ground. */
    const val BURIED = 128

    const val WALK = 0
    const val JUMP = 1
    const val FALL = 2

    /** Spots ([node]) and moves ([edge]) added in any order, then [finish]ed: indices stay. */
    class Graph {
        var size = 0
            private set
        private var xs = IntArray(1024)
        private var ys = IntArray(1024)
        private var zs = IntArray(1024)
        private var floors = DoubleArray(1024)
        private var flagsOf = IntArray(1024)
        private val index = HashMap<Long, Int>()
        private var from = IntArray(4096)
        private var to = IntArray(4096)
        private var kind = ByteArray(4096)
        private var edges = 0
        private val columns = HashMap<Long, IntArray>()
        private lateinit var outStart: IntArray
        private lateinit var outTo: IntArray
        private lateinit var outMove: ByteArray
        private lateinit var inStart: IntArray
        private lateinit var inFrom: IntArray
        private lateinit var inMove: ByteArray

        fun x(i: Int) = xs[i]
        fun y(i: Int) = ys[i]
        fun z(i: Int) = zs[i]
        fun floor(i: Int) = floors[i]
        fun flags(i: Int) = flagsOf[i]
        fun has(i: Int, flag: Int) = flagsOf[i] and flag != 0
        fun at(i: Int) = "[${xs[i]}, ${ys[i]}, ${zs[i]}]"

        /** The spot whose feet are at [x], [y], [z], made when new. */
        fun node(x: Int, y: Int, z: Int): Int = index.getOrPut(Checks.cellKey(x, y, z)) {
            if (size == xs.size) {
                val n = size * 2
                xs = xs.copyOf(n); ys = ys.copyOf(n); zs = zs.copyOf(n); floors = floors.copyOf(n); flagsOf = flagsOf.copyOf(n)
            }
            xs[size] = x; ys[size] = y; zs[size] = z; floors[size] = y.toDouble()
            size++
            size - 1
        }

        fun set(i: Int, floor: Double, flags: Int) {
            floors[i] = floor
            flagsOf[i] = flags
        }

        fun edge(a: Int, b: Int, move: Int) {
            if (edges == from.size) {
                val n = edges * 2
                from = from.copyOf(n); to = to.copyOf(n); kind = kind.copyOf(n)
            }
            from[edges] = a; to[edges] = b; kind[edges] = move.toByte()
            edges++
        }

        fun find(x: Int, y: Int, z: Int): Int? = index[Checks.cellKey(x, y, z)]

        /** The spots of column ([x], [z]), lowest first; after [finish]. */
        fun column(x: Int, z: Int): IntArray = columns[columnKey(x, z)] ?: EMPTY

        /** The spot of column ([x], [z]) whose feet are closest to [y], within [range]. */
        fun nearest(x: Int, y: Int, z: Int, range: Int = 4): Int? = column(x, z).filter { abs(ys[it] - y) <= range }.minByOrNull { abs(ys[it] - y) }

        inline fun out(i: Int, block: (Int, Int) -> Unit) {
            for (e in outStart(i) until outStart(i + 1)) block(outTarget(e), outKind(e))
        }

        inline fun into(i: Int, block: (Int, Int) -> Unit) {
            for (e in inStart(i) until inStart(i + 1)) block(inSource(e), inKind(e))
        }

        fun outStart(i: Int) = outStart[i]
        fun outTarget(e: Int) = outTo[e]
        fun outKind(e: Int) = outMove[e].toInt()
        fun inStart(i: Int) = inStart[i]
        fun inSource(e: Int) = inFrom[e]
        fun inKind(e: Int) = inMove[e].toInt()

        /** Sorts the moves out of and into each spot, and the spots by column. */
        fun finish(): Graph {
            fun csr(key: IntArray, other: IntArray): Triple<IntArray, IntArray, ByteArray> {
                val start = IntArray(size + 1)
                for (e in 0 until edges) start[key[e] + 1]++
                for (i in 0 until size) start[i + 1] += start[i]
                val fill = start.copyOf()
                val targets = IntArray(edges)
                val moves = ByteArray(edges)
                for (e in 0 until edges) {
                    val p = fill[key[e]]++
                    targets[p] = other[e]
                    moves[p] = kind[e]
                }
                return Triple(start, targets, moves)
            }
            csr(from, to).let { (s, t, m) -> outStart = s; outTo = t; outMove = m }
            csr(to, from).let { (s, t, m) -> inStart = s; inFrom = t; inMove = m }
            val byColumn = HashMap<Long, MutableList<Int>>()
            for (i in 0 until size) byColumn.getOrPut(columnKey(xs[i], zs[i])) { ArrayList(2) } += i
            byColumn.forEach { (k, l) -> columns[k] = l.sortedBy { ys[it] }.toIntArray() }
            return this
        }

        private fun columnKey(x: Int, z: Int) = (x.toLong() shl 32) or (z.toLong() and 0xffffffffL)
    }

    /**
     * Adds [walk]'s spots of the columns [core] takes, with the [flags] of each, and their moves (spots of other columns
     * they lead to are made, their flags set when their own tile adds them).
     */
    fun add(graph: Graph, walk: Walk, core: (Int, Int) -> Boolean, flags: (Walk.Node) -> Int) {
        val ids = IntArray(walk.nodes.size) { -1 }
        fun id(i: Int): Int {
            if (ids[i] < 0) walk.nodes[i].let { ids[i] = graph.node(it.x, it.y, it.z) }
            return ids[i]
        }
        for (i in walk.nodes.indices) {
            val n = walk.nodes[i]
            if (!core(n.x, n.z)) continue
            val a = id(i)
            graph.set(a, n.floor, flags(n))
            walk.edges(i) { j, m -> graph.edge(a, id(j), when (m) { Walk.Move.WALK -> WALK; Walk.Move.JUMP -> JUMP; Walk.Move.FALL -> FALL }) }
        }
    }

    /** A connected group of spots ([nodes]) and the spot nearest its middle. */
    class Group(val nodes: IntArray, val centre: Int) {
        val size get() = nodes.size
    }

    /** What the sweep found: [reached] from the start, [back]: from where the start can be reached again. */
    class Result(
        val graph: Graph, val reached: BooleanArray, val back: BooleanArray, val walked: BooleanArray,
        val unreachable: List<Group>, val traps: List<Group>, val jumpOnly: List<Group>,
    )

    /** A move players can make: a fall only from up to [maxDrop]. */
    private fun allowed(g: Graph, a: Int, b: Int, move: Int, maxDrop: Double) = move != FALL || g.floor(a) - g.floor(b) <= maxDrop + 1e-3

    private fun flood(g: Graph, seeds: Collection<Int>, maxDrop: Double, forward: Boolean, jumps: Boolean = true): BooleanArray {
        val seen = BooleanArray(g.size)
        val queue = ArrayDeque<Int>()
        seeds.forEach { if (!seen[it]) { seen[it] = true; queue.add(it) } }
        while (queue.isNotEmpty()) {
            val i = queue.removeFirst()
            if (forward) g.out(i) { j, m -> if (!seen[j] && (jumps || m != JUMP) && allowed(g, i, j, m, maxDrop)) { seen[j] = true; queue.add(j) } }
            else g.into(i) { j, m -> if (!seen[j] && (jumps || m != JUMP) && allowed(g, j, i, m, maxDrop)) { seen[j] = true; queue.add(j) } }
        }
        return seen
    }

    /** Connected groups (moves taken both ways) of the spots [member] takes, biggest first. */
    fun groups(g: Graph, member: (Int) -> Boolean): List<Group> {
        val seen = BooleanArray(g.size)
        val out = ArrayList<Group>()
        for (i in 0 until g.size) {
            if (seen[i] || !member(i)) continue
            val group = ArrayList<Int>()
            val queue = ArrayDeque(listOf(i))
            seen[i] = true
            while (queue.isNotEmpty()) {
                val k = queue.removeFirst()
                group += k
                g.out(k) { j, _ -> if (!seen[j] && member(j)) { seen[j] = true; queue.add(j) } }
                g.into(k) { j, _ -> if (!seen[j] && member(j)) { seen[j] = true; queue.add(j) } }
            }
            val cx = group.sumOf { g.x(it) }.toDouble() / group.size
            val cz = group.sumOf { g.z(it) }.toDouble() / group.size
            out += Group(group.toIntArray(), group.minBy { abs(g.x(it) - cx) + abs(g.z(it) - cz) })
        }
        return out.sortedByDescending { it.size }
    }

    /** Floods [g] from [seeds] with drops up to [maxDrop] and groups what it finds. */
    fun sweep(g: Graph, seeds: Collection<Int>, maxDrop: Double = 3.0): Result {
        val reached = flood(g, seeds, maxDrop, true)
        val back = flood(g, seeds, maxDrop, false)
        val walked = flood(g, seeds, maxDrop, true, jumps = false)
        return Result(
            g, reached, back, walked,
            groups(g) { !reached[it] }, groups(g) { reached[it] && !back[it] }, groups(g) { reached[it] && !walked[it] && back[it] },
        )
    }

    /** The spots on the box's sides, under the open sky: where players come from when no start is given. */
    fun border(g: Graph, minX: Int, minZ: Int, maxX: Int, maxZ: Int): List<Int> = (0 until g.size).filter {
        !g.has(it, COVERED) && !g.has(it, BURIED) && (g.x(it) == minX || g.x(it) == maxX || g.z(it) == minZ || g.z(it) == maxZ)
    }

    private fun extent(g: Graph, group: Group): String {
        val n = group.nodes
        val y0 = n.minOf { g.y(it) }
        val y1 = n.maxOf { g.y(it) }
        return "x ${n.minOf { g.x(it) }}..${n.maxOf { g.x(it) }}, z ${n.minOf { g.z(it) }}..${n.maxOf { g.z(it) }}, y $y0" + if (y1 != y0) "..$y1" else ""
    }

    private fun f1(d: Double) = "%.1f".format(d)

    /**
     * The nearest step between [group] and the spots [other] takes in the columns around it (side by side, then up to
     * [radius] away): the lowest rise from one of those up into the group (null: none lower), and whether one is at the
     * group's own level (a way walled or fenced off).
     */
    private class Entry(val from: Int?, val rise: Double?, val level: Int?, val gap: Int)

    private fun entry(g: Graph, group: Group, other: (Int) -> Boolean, radius: Int = 3): Entry {
        for (r in 1..radius) {
            var best: Int? = null
            var rise = Double.MAX_VALUE
            var level: Int? = null
            for (a in group.nodes) for (dx in -r..r) for (dz in -r..r) {
                // Players move to the 4 sides: a diagonal neighbour is no step.
                if (max(abs(dx), abs(dz)) != r || (r == 1 && dx != 0 && dz != 0)) continue
                for (o in g.column(g.x(a) + dx, g.z(a) + dz)) {
                    if (!other(o)) continue
                    val d = g.floor(a) - g.floor(o)
                    if (abs(d) <= 0.6) { if (level == null) level = o; continue }
                    if (d > 0.6 && d < rise) { rise = d; best = o }
                }
            }
            if (best != null || level != null) return Entry(best, best?.let { rise }, level, r)
        }
        return Entry(null, null, null, 0)
    }

    /** The lowest climb out of [group] to a spot [out] takes next to it, and that spot. */
    private fun exit(g: Graph, group: Group, out: (Int) -> Boolean): Pair<Double, Int>? {
        var best: Pair<Double, Int>? = null
        for (a in group.nodes) for ((dx, dz) in SIDES) for (o in g.column(g.x(a) + dx, g.z(a) + dz)) {
            if (!out(o)) continue
            val up = g.floor(o) - g.floor(a)
            if (up > 0 && (best == null || up < best.first)) best = up to o
        }
        return best
    }

    private val SIDES = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /** Whether [group] holds 2 x 2 spots at one level: a platform, not the top of a wall or a kerb. */
    private fun platform(g: Graph, group: Group): Boolean {
        val keys = group.nodes.map { Checks.cellKey(g.x(it), g.y(it), g.z(it)) }.toHashSet()
        return group.nodes.any { a ->
            val x = g.x(a); val y = g.y(a); val z = g.z(a)
            Checks.cellKey(x + 1, y, z) in keys && Checks.cellKey(x, y, z + 1) in keys && Checks.cellKey(x + 1, y, z + 1) in keys
        }
    }

    /** Counts of what [group]'s spots are. */
    private class Make(g: Graph, group: Group) {
        val stairs = group.nodes.count { g.has(it, STAIRS) }
        val climb = group.nodes.count { g.has(it, CLIMB) }
        val used = group.nodes.count { g.has(it, USED) }
        val natural = group.nodes.count { g.has(it, NATURAL) }
        val leaves = group.nodes.count { g.has(it, LEAVES) }
        val buried = group.nodes.count { g.has(it, BURIED) }
        val water = group.nodes.count { g.has(it, WATER) }
        /** Its stairs don't ask for a way up: terrain shaping, roofs. */
        var terrain = false
        val meant get() = climb + used > 0 || (stairs > 0 && !terrain)
        fun signs() = listOfNotNull(
            if (stairs > 0 && !terrain) "$stairs stair step${if (stairs == 1) "" else "s"}" else null,
            if (climb > 0) "a ladder" else null,
            if (used > 0) "a door, container or furniture players use" else null,
        ).joinToString(", ")
    }

    /** Totals of what [issues] leaves out: places nobody needs to reach (roofs, wall tops, canopies) and air pockets. */
    class Counts {
        var tops = 0
        var topSpots = 0
        var pockets = 0
    }

    /**
     * The findings of [result]: kind `reach` (places nobody reaches that look meant to be, a step too high, terrain
     * walled off; traps) and kind `stairs` (platforms reached only by jumping a 1-block step). [inside] keeps the
     * findings whose spot is in the area checked; [counts] gets what is left out.
     */
    fun issues(result: Result, inside: (Int, Int, Int) -> Boolean = { _, _, _ -> true }, counts: Counts = Counts()): List<Checks.Issue> {
        val g = result.graph
        val out = ArrayList<Checks.Issue>()
        fun issue(kind: String, severity: Checks.Severity, at: Int, text: String, hint: String, weight: Double) {
            if (inside(g.x(at), g.y(at), g.z(at))) out += Checks.Issue(kind, severity, g.x(at), g.y(at), g.z(at), text, hint, weight)
        }
        for (group in result.unreachable) {
            val m = Make(g, group)
            val c = group.centre
            if (m.buried * 2 >= group.size) { counts.pockets++; continue }
            // Stairs blocks in natural ground shape the terrain (a rocky slope): they don't ask for a way up.
            m.terrain = m.natural * 2 >= group.size
            val e = entry(g, group, { result.reached[it] })
            // Stairs far over the floor, or a place standing mostly on stairs, are roofs.
            if (m.stairs * 3 >= group.size * 2 || (e.rise ?: 0.0) > 4.0) m.terrain = true
            if (m.leaves * 2 >= group.size && !m.meant) { counts.tops++; counts.topSpots += group.size; continue }
            val step = e.rise?.takeIf { it <= 2.6 }
            val natural = m.natural * 2 >= group.size
            val where = "${group.size} walkable spot${if (group.size == 1) "" else "s"} nobody reaches from the start (${extent(g, group)})"
            val near = e.from?.let { "; the nearest reached floor is ${f1(e.rise!!)} below at ${g.at(it)}" } ?: ""
            when {
                m.meant -> issue(
                    "reach", Checks.Severity.ERROR, c, "$where, with ${m.signs()}$near",
                    e.from?.let { "add stairs or a ramp up from ${g.at(it)} (a rise of ${f1(e.rise!!)})" } ?: e.level?.let { "open a way in from ${g.at(it)}" }
                        ?: "connect it to the walkable network, or remove what invites players there",
                    group.size * 4.0,
                )

                step != null && step <= 1.3 && group.size >= 2 -> issue(
                    "reach", if (natural) Checks.Severity.WARNING else Checks.Severity.ERROR, c,
                    "$where: a ${f1(step)} step up from ${g.at(e.from!!)} players can't jump (a block over their head there)",
                    "clear the blocks over ${g.at(e.from)} or put a stair there", group.size.toDouble(),
                )

                step != null && group.size >= 2 -> issue(
                    "reach", if (natural) Checks.Severity.WARNING else Checks.Severity.ERROR, c,
                    "$where: a step of ${f1(step)} up from ${g.at(e.from!!)} with no stair",
                    "add a stair or slab step at ${g.at(e.from)}, or lower the step to 1 block", group.size * (3.0 - step),
                )

                e.level != null && group.size >= 4 && !natural -> issue(
                    "reach", Checks.Severity.WARNING, c, "$where: closed off at the level of ${g.at(e.level)} next to it (walls, fences or furniture in the way)",
                    "open a way through from ${g.at(e.level)}, or make plain why it's closed", group.size.toDouble(),
                )

                natural && group.size >= 24 -> issue(
                    "reach", Checks.Severity.WARNING, c, "$where: terrain no path leads to$near",
                    "fine for scenery; else grade a path or add steps up to it", group.size / 4.0,
                )

                else -> { counts.tops++; counts.topSpots += group.size }
            }
        }
        for (group in result.traps) {
            val m = Make(g, group)
            val way = exit(g, group) { result.back[it] }
            issue(
                "reach", Checks.Severity.ERROR, group.centre,
                "${group.size} spot${if (group.size == 1) "" else "s"} ${if (m.water > 0) "in water " else ""}players can drop into and not leave without a double jump (${extent(g, group)})" +
                    (way?.let { (up, o) -> ": the lowest way out is ${f1(up)} up at ${g.at(o)}" } ?: ": no way out"),
                way?.let { (_, o) -> "add a step or stairs up to ${g.at(o)}, fill it in, or fence it off" } ?: "fill it in or fence it off",
                group.size * 2.0 + (way?.first ?: 4.0),
            )
        }
        for (group in result.jumpOnly) {
            val m = Make(g, group)
            if (m.natural * 2 >= group.size || group.size < 4 || !platform(g, group)) continue
            val e = entry(g, group, { result.walked[it] }, 1)
            issue(
                "stairs", Checks.Severity.WARNING, group.centre,
                "${group.size} spots (${extent(g, group)}) are reached only by jumping a ${e.rise?.let(::f1) ?: "1-block"} step" + (e.from?.let { " from ${g.at(it)}" } ?: ""),
                "add a stair or a slab step" + (e.from?.let { " at ${g.at(it)}" } ?: ""), group.size.toDouble(),
            )
        }
        return out
    }

    /** The largest of [groups]' sizes, 0 for none. */
    fun largest(groups: List<Group>) = groups.maxOfOrNull { it.size } ?: 0

    private val EMPTY = IntArray(0)

    /** How many spots are in [groups]. */
    fun spots(groups: List<Group>) = groups.sumOf { it.size }

}
