package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import org.bukkit.block.BlockFace

/**
 * The `facing` check: floor furniture turned the wrong way. A piece's front is the side players use (a cabinet's
 * doors, a screen, a desk's kneehole, a counter's customers' side), and a seat faces the way its sitter looks, so a
 * chair and its desk face each other. Finds the front of a used or two-faced piece straight into a wall; a seat with a
 * back that turns it to the table beside it while facing nothing, or that faces a wall a block away; a desk turning its
 * back (no kneehole there) to the seat in front of it; a used piece whose front other furniture blocks while its back is
 * free. Works on plain values: [World] is what it needs of the blocks, [Looks] of the models.
 */
object Facing {
    /** The blocks around the furniture. */
    interface World {
        /** A full block players can't stand in (a wall, the floor), barriers left out. */
        fun full(x: Int, y: Int, z: Int): Boolean
    }

    /** What the check needs of a placed piece's model; by default nothing is known. */
    interface Looks {
        /** How high its model reaches over its root block's floor, in blocks; null when unknown. */
        fun top(f: Furniture.Placed): Double? = null

        /** Its model differs front to back (a chair's back, a desk's modesty panel); a stool or a table doesn't. */
        fun twoFaced(f: Furniture.Placed): Boolean = false

        /** Its model has a kneehole on its front: one sits at its front (a desk), not at its back (a counter). */
        fun kneehole(f: Furniture.Placed): Boolean = false

        /** The flat tops of its model, as placed: x0, z0, x1, z1 and their height y, in the world. */
        fun tops(f: Furniture.Placed): List<DoubleArray> = emptyList()
    }

    /** A finding: the furniture at [at] (a root), what is wrong. */
    class Finding(val at: Furniture.Placed, val text: String)

    private val SIDES = listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST)

    /** The side the front of furniture placed with [yaw] looks to (0 north, 90 east): toward the player who placed it. */
    fun front(yaw: Float): BlockFace = SIDES[Math.floorMod(Math.round(yaw / 90f), 4)]

    /** Whether [f] is an 8-step piece turned about 45°: its front has no one side (a 4-step one faces the side its yaw rounds to). */
    private fun diagonal(f: Furniture.Placed) = f.rotations >= 8 && Math.abs(Math.floorMod(Math.round(f.yaw), 90) - 45) < 15

    /** The findings among [furniture]: every piece around, so its neighbours are known. */
    fun check(world: World, furniture: List<Furniture.Placed>, looks: Looks = object : Looks {}): List<Finding> {
        val at = HashMap<BlockVector3, Furniture.Placed>()
        for (f in furniture) {
            at[BlockVector3.at(f.x, f.y, f.z)] = f
            f.cells.forEach { at[it] = f }
        }
        fun full(c: BlockVector3) = world.full(c.x(), c.y(), c.z())
        fun low(f: Furniture.Placed) = (looks.top(f) ?: 1.0) < 0.6
        // A top one sits at: a table's, a desk's, a counter's
        fun tableHigh(f: Furniture.Placed) = !f.seat && looks.top(f)?.let { it in 0.55..1.35 } == true
        val floor = furniture.filter { onFloor(world, it, at) && !diagonal(it) }
        val out = ArrayList<Finding>()
        // What seats look at: the piece, how far, from which side, and whether it shows them its back
        class View(val seat: Furniture.Placed, val near: Boolean, val side: BlockFace, val back: Boolean)
        val views = LinkedHashMap<Furniture.Placed, MutableList<View>>()
        for (f in floor) {
            val front = front(f.yaw)
            val cells = allCells(f)
            val base = cells.filter { it.y() == f.y }
            val ahead = shifted(base, front, 1).filter { it !in base }
            val behind = shifted(base, front.oppositeFace, 1).filter { it !in base }
            fun other(c: BlockVector3) = at[c]?.takeIf { it !== f }
            val backFree = behind.isNotEmpty() && behind.none { full(it) || other(it) != null }
            val aheadAll = shifted(cells, front, 1).filter { it !in cells }
            // A piece with a front (used, or not the same from behind): a crate or a tyre stack faces nowhere
            if ((f.interactive || looks.twoFaced(f)) && aheadAll.isNotEmpty() && aheadAll.all(::full)) {
                out += Finding(f, "${f.id} faces ${name(front)} straight into a wall" +
                    if (backFree) ", its back to the open floor: turn it to face ${name(front.oppositeFace)}" else ": check its facing")
                continue
            }
            if (!f.seat) {
                // A used piece whose front other furniture fills while its back is free floor
                if (f.interactive && backFree && ahead.isNotEmpty() && ahead.all { c -> other(c)?.let { it.cells.contains(c) && !low(it) } == true }) {
                    out += Finding(f, "${f.id}'s front (${name(front)}) is blocked by ${other(ahead.first())!!.id} and its back is free: " +
                        "turn it to face ${name(front.oppositeFace)}")
                }
                continue
            }
            val aheadFree = ahead.none { other(it) != null || full(it) }
            if (looks.twoFaced(f)) {
                // A seat with a back (a chair, a bench, a sofa): a stool faces nowhere
                val table = behind.firstNotNullOfOrNull { c -> other(c)?.takeIf(::tableHigh) }
                if (table != null && aheadFree) {
                    out += Finding(f, "${f.id} (a seat) turns its back to the ${table.id} at ${fmt(table)}: turn it to face ${name(front.oppositeFace)}")
                    continue
                }
                if (aheadFree && ahead.isNotEmpty() && shifted(base, front, 2).filter { it !in base }.all(::full)) {
                    out += Finding(f, "${f.id} (a seat) faces a wall a block away (${name(front)}): turn it toward the room")
                    continue
                }
            }
            // What it looks at, past low pieces: a desk facing the same way turns its back to it
            for (k in 1..3) {
                val row = shifted(base, front, k).filter { it !in base }
                if (row.isEmpty() || row.any(::full)) break
                val seen = row.firstNotNullOfOrNull(::other) ?: continue
                if (seen.seat) break
                if (low(seen)) continue
                if (!diagonal(seen)) views.getOrPut(seen) { ArrayList() } += View(f, k == 1, front, front(seen.yaw) == front)
                break
            }
        }
        out += beside(furniture.filter { onFloor(world, it, at) }, looks, ::tableHigh)
        for ((desk, seen) in views) {
            if (desk !in floor || !looks.kneehole(desk)) continue
            // Its own seats are those at it; else those looking at it from further
            val own = seen.filter { it.near }.ifEmpty { seen }
            // Seats at it from several sides make it a table; one at its front is its sitter (a class may look at its back)
            if (own.map { it.side }.toSet().size > 1 || own.any { !it.back }) continue
            val seat = own.first().seat
            out += Finding(desk, "${desk.id} turns its back to the ${seat.id} at ${fmt(seat)} in front of it: turn it to face ${name(front(seat.yaw).oppositeFace)}")
        }
        return out
    }

    /**
     * Seats looking past their table: a table top (0.6 to 1.2 over the floor) beside the seat within 1.5 blocks and none
     * ahead of it. The table is the seat's own piece (a set modelled with its chairs facing its front) or, for a seat
     * with a back, a [tableHigh] piece next to it.
     */
    private fun beside(floor: List<Furniture.Placed>, looks: Looks, tableHigh: (Furniture.Placed) -> Boolean): List<Finding> {
        val out = ArrayList<Finding>()
        val tops = floor.flatMap { p -> looks.tops(p).map { p to it } }
        for (f in floor) {
            if (!f.seat || f.seatOffsets.isEmpty()) continue
            val (lx, lz) = Clutter.front(f.yaw)
            for (seat in Clutter.seatPositions(f)) {
                var ahead = false
                var side: Pair<Furniture.Placed, String>? = null
                for ((owner, t) in tops) {
                    if (owner !== f && !(looks.twoFaced(f) && !owner.seat && tableHigh(owner))) continue
                    if (t[4] - f.y !in 0.6..1.2 || (seat[0] in t[0]..t[2] && seat[2] in t[1]..t[3])) continue
                    val dx = seat[0].coerceIn(t[0], t[2]) - seat[0]
                    val dz = seat[2].coerceIn(t[1], t[3]) - seat[2]
                    if (Math.hypot(dx, dz) > 1.5) continue
                    val along = dx * lx + dz * lz
                    val across = Math.abs(dx * lz - dz * lx)
                    if (along >= 0.15 && across <= 0.75) ahead = true
                    else if (across >= 0.4 && along in -0.5..0.5 && side == null) side = owner to (if (Math.abs(dx) >= Math.abs(dz)) (if (dx > 0) "east" else "west") else (if (dz > 0) "south" else "north"))
                }
                val (owner, toward) = side ?: continue
                if (ahead) continue
                val looking = name(front(f.yaw))
                out += Finding(
                    f, "${f.id}'s seat at [%.1f, %.1f] looks $looking while its table is to its $toward".format(seat[0], seat[2]) +
                        if (owner === f) " (in its own model: the seat faces the piece's front, the table is beside it): turn the seats in its model to face the table"
                        else " (${owner.id} at ${fmt(owner)}): turn it to face $toward",
                )
                break
            }
        }
        return out
    }

    /**
     * Seen from the front and from the back along x ([alongX]) or z, how deep a model ([boxes]: its elements' bounds in
     * blocks, as placed) starts at each 1/16 block of its outline between heights [y0] and [y1]: the share of that
     * outline starting deeper from the [lowSide] (low x or z) than from the other side, and the share the other way.
     */
    private fun depths(boxes: List<Pair<DoubleArray, DoubleArray>>, alongX: Boolean, y0: Double, y1: Double): Pair<Double, Double> {
        if (boxes.isEmpty()) return 0.0 to 0.0
        val d = if (alongX) 0 else 2
        val u = if (alongX) 2 else 0
        val lo = DoubleArray(3) { i -> boxes.minOf { it.first[i] } }
        val hi = DoubleArray(3) { i -> boxes.maxOf { it.second[i] } }
        val nu = Math.ceil((hi[u] - lo[u]) * 16).toInt().coerceIn(1, 128)
        val nv = Math.ceil((minOf(hi[1], y1) - maxOf(lo[1], y0)) * 16).toInt().coerceIn(0, 128)
        var cells = 0
        var lowDeeper = 0
        var highDeeper = 0
        for (i in 0 until nu) for (j in 0 until nv) {
            val pu = lo[u] + (i + 0.5) / 16
            val pv = maxOf(lo[1], y0) + (j + 0.5) / 16
            var near = Double.MAX_VALUE
            var far = -Double.MAX_VALUE
            for ((a, b) in boxes) {
                if (pu < a[u] || pu > b[u] || pv < a[1] || pv > b[1] || b[d] - a[d] < 1e-6) continue
                near = minOf(near, a[d])
                far = maxOf(far, b[d])
            }
            if (near == Double.MAX_VALUE) continue
            cells++
            val diff = (near - lo[d]) - (hi[d] - far)
            if (diff > 2.5 / 16) lowDeeper++ else if (diff < -2.5 / 16) highDeeper++
        }
        return if (cells == 0) 0.0 to 0.0 else lowDeeper.toDouble() / cells to highDeeper.toDouble() / cells
    }

    /** Whether a model ([boxes], as placed facing [front]) differs front to back over its whole height. */
    fun twoFaced(boxes: List<Pair<DoubleArray, DoubleArray>>, front: BlockFace): Boolean {
        val (a, b) = depths(boxes, front.modX != 0, -1e9, 1e9)
        return a + b > 0.12
    }

    /**
     * Whether a model ([boxes], as placed facing [front], standing on [floor]) is recessed on its front at knee height
     * (0.1 to 0.6 over the floor): a desk's kneehole closed by a panel at its back.
     */
    fun kneehole(boxes: List<Pair<DoubleArray, DoubleArray>>, front: BlockFace, floor: Double): Boolean {
        val (lowDeeper, highDeeper) = depths(boxes, front.modX != 0, floor + 0.1, floor + 0.6)
        // The front is the low side when it faces north or west
        val frontDeeper = if (front.modX + front.modZ < 0) lowDeeper else highDeeper
        return frontDeeper > 0.15
    }

    /** Standing on a floor (not hung on a wall or under a ceiling): it may go on floors, and something holds it from under. */
    private fun onFloor(world: World, f: Furniture.Placed, at: Map<BlockVector3, Furniture.Placed>): Boolean {
        if (f.surfaces.isNotEmpty() && "floor" !in f.surfaces) return false
        if (f.surfaces.size <= 1) return true
        val under = BlockVector3.at(f.x, f.y - 1, f.z)
        return world.full(under.x(), under.y(), under.z()) || at[under]?.let { it !== f } == true
    }

    private fun allCells(f: Furniture.Placed): List<BlockVector3> = f.cells.ifEmpty { listOf(BlockVector3.at(f.x, f.y, f.z)) }

    private fun shifted(cells: List<BlockVector3>, side: BlockFace, k: Int) = cells.map { BlockVector3.at(it.x() + side.modX * k, it.y(), it.z() + side.modZ * k) }

    private fun name(face: BlockFace) = face.name.lowercase()

    private fun fmt(f: Furniture.Placed) = "[${f.x}, ${f.y}, ${f.z}]"
}
