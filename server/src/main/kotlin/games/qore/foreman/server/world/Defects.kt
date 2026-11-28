package games.qore.foreman.server.world

import java.util.BitSet

/**
 * A box of block classes ([Defects] constants), a byte per block, for [Defects.search]: x, then z, then y fastest. Its
 * outer x and z layer is the ring of blocks around the box: they hold what touches them and are never reported.
 */
class DefectGrid(val nx: Int, val ny: Int, val nz: Int) {
    val cells = ByteArray(nx * ny * nz)
    val size get() = cells.size

    fun index(x: Int, y: Int, z: Int) = (x * nz + z) * ny + y
    fun x(i: Int) = i / (nz * ny)
    fun z(i: Int) = i / ny % nz
    fun y(i: Int) = i % ny

    operator fun get(x: Int, y: Int, z: Int): Byte = cells[index(x, y, z)]
    operator fun set(x: Int, y: Int, z: Int, c: Byte) {
        cells[index(x, y, z)] = c
    }

    fun ring(x: Int, z: Int) = x == 0 || z == 0 || x == nx - 1 || z == nz - 1
}

/**
 * Map QA on a [DefectGrid], with no server types: what holds on to the ground (the box's bottom layer and the blocks
 * around it), the groups of blocks nothing holds (floating blocks, leaves, trees), the trunks that end in the air, and
 * where trees touch other blocks. Leaves and logs hold each other by a corner too (crowns and diagonal branches); a
 * plant holds only plants (vines, a tall plant's top half), so a block resting on a flower floats; a barrier holds only
 * what stands on it (an invisible wall around a map holds nothing beside it).
 */
object Defects {
    const val AIR: Byte = 0
    /** Natural ground: dirt, stone, sand… */
    const val GROUND: Byte = 1
    /** Any other block with collision: what builds are made of. */
    const val SOLID: Byte = 2
    /** A log standing upright (axis y). */
    const val LOG_Y: Byte = 3
    /** A log lying (axis x or z): a branch. */
    const val LOG: Byte = 4
    const val LEAVES: Byte = 5
    /** Plants and other blocks without collision that stand or hang on another: grass, flowers, torches, vines… */
    const val PLANT: Byte = 6
    const val LIQUID: Byte = 7
    /** Barriers: collision nobody sees, held like any block, holding only what stands on it (and other barriers). */
    const val INVISIBLE: Byte = 8

    /** Blocks of a group nothing holds kept in [Loose.cells] (the rest only counted). */
    const val KEEP = 4096
    /** Contacts kept per tree. */
    private const val KEEP_CONTACTS = 4096

    fun counts(c: Byte) = c != AIR
    fun isLog(c: Byte) = c == LOG_Y || c == LOG
    fun isTree(c: Byte) = c == LOG_Y || c == LOG || c == LEAVES

    /** Whether [from], held, holds its neighbour [to]: a plant holds only plants. */
    private fun carries(from: Byte, to: Byte) = from != PLANT || to == PLANT

    /**
     * A group of blocks that nothing holds, by [kind]: `cut_trees` (logs and leaves: a tree or part of one), `floating_leaves`
     * (mostly leaves: what is left of a crown), `floating` (the rest). [classes]: how many of each class; [cells]: the
     * first [KEEP] of them; [min] and [max]: its bounds in grid coordinates.
     */
    class Loose(val kind: String, val size: Int, val classes: IntArray, val cells: IntArray, val min: IntArray, val max: IntArray) {
        val first get() = cells[0]

        /** Only leaves and plants. */
        val leafy get() = classes[LEAVES.toInt()] > 0 && classes[LEAVES.toInt()] + classes[PLANT.toInt()] == size

        /** Safe to remove: leaves and plants only, a single block, or a few plants. */
        val fixable get() = size <= KEEP && (leafy || size == 1 || (classes[PLANT.toInt()] == size && size <= 16))
    }

    /** A trunk ending over air or liquid ([onto]), [gap] blocks above what is under it (or the box's bottom). */
    class Foot(val cell: Int, val gap: Int, val onto: Byte)

    /**
     * A tree: logs and leaves joined to each other (by a face or a corner), the ring left out. [held]: something holds
     * it. [feet]: its trunks ending in the air below its crown. [contacts]: pairs of one of its cells and a [SOLID]
     * block touching it by a face (the blocks beside the foot of its lowest log left out: paving around a trunk).
     * [onGround]: one of its leaves rests on a block (a bush or a hedge, when it has no logs).
     */
    class Tree(
        val cells: IntArray, val logs: Int, val leaves: Int, val held: Boolean, val feet: List<Foot>, val contacts: IntArray,
        val onGround: Boolean,
    )

    class Result(val held: BitSet, val loose: List<Loose>, val trees: List<Tree>) {
        /** Blocks nothing holds. */
        val looseBlocks get() = loose.sumOf { it.size.toLong() }
    }

    private val FACES = arrayOf(intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 1, 0), intArrayOf(0, -1, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1))
    private val CORNERS = buildList {
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) if (kotlin.math.abs(dx) + kotlin.math.abs(dy) + kotlin.math.abs(dz) > 1) add(intArrayOf(dx, dy, dz))
    }.toTypedArray()
    /** [FACES], then [CORNERS]. */
    private val ALL = FACES + CORNERS

    fun search(grid: DefectGrid): Result {
        val held = hold(grid)
        return Result(held, loose(grid, held), trees(grid, held))
    }

    /** Everything held: from the bottom layer and the ring, through faces (corners between tree blocks). */
    fun hold(grid: DefectGrid): BitSet {
        val cells = grid.cells
        val held = BitSet(grid.size)
        val queue = IntQueue()
        for (x in 0 until grid.nx) for (z in 0 until grid.nz) {
            val ring = grid.ring(x, z)
            for (y in 0 until grid.ny) {
                val i = grid.index(x, y, z)
                if (counts(cells[i]) && (ring || y == 0)) { held.set(i); queue.add(i) }
            }
        }
        while (queue.isNotEmpty()) {
            val i = queue.poll()
            val c = cells[i]
            val x = grid.x(i); val y = grid.y(i); val z = grid.z(i)
            for (d in FACES) {
                val nx = x + d[0]; val ny = y + d[1]; val nz = z + d[2]
                if (nx < 0 || ny < 0 || nz < 0 || nx >= grid.nx || ny >= grid.ny || nz >= grid.nz) continue
                val j = grid.index(nx, ny, nz)
                val n = cells[j]
                if (!held[j] && counts(n) && carries(c, n) && (c != INVISIBLE || n == INVISIBLE || d[1] == 1)) { held.set(j); queue.add(j) }
            }
            if (!isTree(c)) continue
            for (d in CORNERS) {
                val nx = x + d[0]; val ny = y + d[1]; val nz = z + d[2]
                if (nx < 0 || ny < 0 || nz < 0 || nx >= grid.nx || ny >= grid.ny || nz >= grid.nz) continue
                val j = grid.index(nx, ny, nz)
                if (!held[j] && isTree(cells[j])) { held.set(j); queue.add(j) }
            }
        }
        return held
    }

    /** The groups of blocks [held] leaves out, joined like [hold] joins them. */
    fun loose(grid: DefectGrid, held: BitSet): List<Loose> {
        val cells = grid.cells
        val seen = BitSet(grid.size)
        val out = ArrayList<Loose>()
        val queue = IntQueue()
        for (x in 1 until grid.nx - 1) for (z in 1 until grid.nz - 1) for (y in 0 until grid.ny) {
            val start = grid.index(x, y, z)
            if (!counts(cells[start]) || held[start] || seen[start]) continue
            seen.set(start)
            queue.add(start)
            val classes = IntArray(9)
            val kept = IntList()
            val min = intArrayOf(x, y, z)
            val max = intArrayOf(x, y, z)
            var size = 0
            while (queue.isNotEmpty()) {
                val i = queue.poll()
                val c = cells[i]
                size++
                classes[c.toInt()]++
                if (kept.size < KEEP) kept.add(i)
                val cx = grid.x(i); val cy = grid.y(i); val cz = grid.z(i)
                min[0] = minOf(min[0], cx); min[1] = minOf(min[1], cy); min[2] = minOf(min[2], cz)
                max[0] = maxOf(max[0], cx); max[1] = maxOf(max[1], cy); max[2] = maxOf(max[2], cz)
                for (k in 0 until if (isTree(c)) ALL.size else FACES.size) {
                    val d = ALL[k]
                    val nx = cx + d[0]; val ny = cy + d[1]; val nz = cz + d[2]
                    if (nx < 1 || ny < 0 || nz < 1 || nx >= grid.nx - 1 || ny >= grid.ny || nz >= grid.nz - 1) continue
                    val j = grid.index(nx, ny, nz)
                    val n = cells[j]
                    if (seen[j] || held[j] || !counts(n)) continue
                    if (k >= FACES.size && !isTree(n)) continue
                    seen.set(j)
                    queue.add(j)
                }
            }
            val logs = classes[LOG_Y.toInt()] + classes[LOG.toInt()]
            val leaves = classes[LEAVES.toInt()]
            val kind = when {
                logs > 0 && leaves > 0 -> "cut_trees"
                leaves * 2 >= size -> "floating_leaves"
                else -> "floating"
            }
            out += Loose(kind, size, classes, kept.toArray(), min, max)
        }
        return out
    }

    /** Every tree of the box (the ring aside), with its trunks ending in the air and the blocks touching it. */
    fun trees(grid: DefectGrid, held: BitSet): List<Tree> {
        val cells = grid.cells
        val seen = BitSet(grid.size)
        val out = ArrayList<Tree>()
        val queue = IntQueue()
        for (x in 1 until grid.nx - 1) for (z in 1 until grid.nz - 1) for (y in 0 until grid.ny) {
            val start = grid.index(x, y, z)
            if (!isTree(cells[start]) || seen[start]) continue
            seen.set(start)
            queue.add(start)
            val members = IntList()
            while (queue.isNotEmpty()) {
                val i = queue.poll()
                members.add(i)
                val cx = grid.x(i); val cy = grid.y(i); val cz = grid.z(i)
                for (d in ALL) {
                    val nx = cx + d[0]; val ny = cy + d[1]; val nz = cz + d[2]
                    if (nx < 1 || ny < 0 || nz < 1 || nx >= grid.nx - 1 || ny >= grid.ny || nz >= grid.nz - 1) continue
                    val j = grid.index(nx, ny, nz)
                    if (!seen[j] && isTree(cells[j])) { seen.set(j); queue.add(j) }
                }
            }
            out += tree(grid, held, members.toArray())
        }
        return out
    }

    private fun tree(grid: DefectGrid, held: BitSet, members: IntArray): Tree {
        val cells = grid.cells
        var logs = 0
        var leaves = 0
        var lowestLeaf = Int.MAX_VALUE
        var lowestLog = Int.MAX_VALUE
        var isHeld = false
        var onGround = false
        for (i in members) {
            val c = cells[i]
            val y = grid.y(i)
            if (isLog(c)) { logs++; lowestLog = minOf(lowestLog, y) } else { leaves++; lowestLeaf = minOf(lowestLeaf, y) }
            if (held[i]) isHeld = true
            if (c == LEAVES && y > 0 && cells[i - 1].let { counts(it) && it != LEAVES && it != PLANT && it != LIQUID }) onGround = true
        }
        val feet = ArrayList<Foot>()
        val contacts = IntList()
        for (i in members) {
            val c = cells[i]
            val x = grid.x(i); val y = grid.y(i); val z = grid.z(i)
            if (c == LOG_Y && y > 0 && y < lowestLeaf) foot(grid, x, y, z)?.let { feet += it }
            if (contacts.size >= KEEP_CONTACTS * 2) continue
            for (d in FACES) {
                val nx = x + d[0]; val ny = y + d[1]; val nz = z + d[2]
                if (nx < 0 || ny < 0 || nz < 0 || nx >= grid.nx || ny >= grid.ny || nz >= grid.nz) continue
                val j = grid.index(nx, ny, nz)
                if (cells[j] != SOLID) continue
                // Paving, a curb or a planter around the foot of the trunk.
                if (isLog(c) && y == lowestLog && d[1] == 0) continue
                contacts.add(i)
                contacts.add(j)
            }
        }
        return Tree(members, logs, leaves, isHeld, feet, contacts.toArray(), onGround)
    }

    /**
     * The upright log at [x], [y], [z] when it is a trunk ending in the air or in a liquid: nothing under it (past plants)
     * and no log beside it or under its sides (a branch joint, a trunk bending), with how far down something is.
     */
    private fun foot(grid: DefectGrid, x: Int, y: Int, z: Int): Foot? {
        val cells = grid.cells
        for (dx in -1..1) for (dz in -1..1) {
            val nx = x + dx; val nz = z + dz
            if (nx < 0 || nz < 0 || nx >= grid.nx || nz >= grid.nz) continue
            if ((dx != 0 || dz != 0) && isLog(cells[grid.index(nx, y, nz)])) return null
            if (isLog(cells[grid.index(nx, y - 1, nz)])) return null
        }
        var k = y - 1
        while (k >= 0 && cells[grid.index(x, k, z)] == PLANT) k--
        if (k < 0) return null
        val onto = cells[grid.index(x, k, z)]
        if (onto != AIR && onto != LIQUID) return null
        var gap = 0
        while (k >= 0 && cells[grid.index(x, k, z)].let { !counts(it) || it == LIQUID || it == PLANT }) { gap++; k-- }
        return Foot(grid.index(x, y, z), gap, onto)
    }

    /** A growable queue of ints. */
    class IntQueue {
        private var items = IntArray(1024)
        private var head = 0
        private var tail = 0
        private var count = 0

        fun isNotEmpty() = count > 0

        fun add(v: Int) {
            if (count == items.size) {
                val grown = IntArray(items.size * 2)
                for (k in 0 until count) grown[k] = items[(head + k) % items.size]
                items = grown
                head = 0
                tail = count
            }
            items[tail] = v
            tail = (tail + 1) % items.size
            count++
        }

        fun poll(): Int {
            val v = items[head]
            head = (head + 1) % items.size
            count--
            return v
        }
    }

    /** A growable list of ints. */
    class IntList {
        private var items = IntArray(16)
        var size = 0
            private set

        fun add(v: Int) {
            if (size == items.size) items = items.copyOf(size * 2)
            items[size++] = v
        }

        fun toArray(): IntArray = items.copyOf(size)
    }
}
