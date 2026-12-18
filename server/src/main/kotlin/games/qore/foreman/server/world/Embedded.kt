package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Material
import java.util.UUID
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The `embedded` check: placed furniture whose model goes into the world's blocks (a bench sunk into a planter's wall,
 * a cabinet through a wall), measured element by element against each block's collision boxes as the shortest move
 * that parts them, at its root's level and above (what is under it is the `furniture` check's sinking); and floor
 * furniture whose own collision cell is walled in by blocks on three sides and above (put into a wall, a block
 * replaced by its cell). Blocks the packs draw as nothing and every furniture's cells are left out.
 */
object Embedded {
    /** How far a model may touch a block unnoticed (a pixel of overlap against a wall). */
    const val TOUCH = 0.08

    /** The deepest that [solids] go into [blocks] (each block's collision boxes in the world), with that block. */
    fun deepest(solids: List<Solid>, blocks: List<Pair<BlockVector3, List<Solid>>>): Pair<Double, BlockVector3?> {
        var best = 0.0
        var where: BlockVector3? = null
        for ((at, boxes) in blocks) for (b in boxes) for (s in solids) {
            if (!s.near(b, TOUCH)) continue
            val d = s.depth(b)
            if (d > best) { best = d; where = at }
        }
        return best to where
    }

    /** A block's collision boxes at [x], [y], [z] as solids, fences and walls cut at the block's top. */
    private fun boxes(shape: Shape, x: Int, y: Int, z: Int) = shape.boxes.map {
        Solid.box(x + it.minX, y + it.minY, z + it.minZ, x + it.maxX, y + min(it.maxY, 1.0), z + it.maxZ)
    }

    private val SIDES = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    fun check(grid: Grid, furniture: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val cells = HashSet<Long>()
        furniture.forEach { f -> f.cells.forEach { cells += Checks.cellKey(it.x(), it.y(), it.z()) } }
        fun drawn(x: Int, y: Int, z: Int) = !Models.block(grid.data(x, y, z)).empty
        fun blocking(x: Int, y: Int, z: Int) = grid.inside(x, y, z) && Checks.cellKey(x, y, z) !in cells && !grid.shape(x, y, z).empty &&
            grid.type(x, y, z) != Material.BARRIER && drawn(x, y, z)
        for (f in furniture) {
            val floorPiece = f.surfaces.isEmpty() || "floor" in f.surfaces
            val m = visuals[f.entity]?.takeIf { it.solids.isNotEmpty() }
            if (m != null) {
                val blocks = ArrayList<Pair<BlockVector3, List<Solid>>>()
                // Hung on a wall or a ceiling, the block it hangs on is its support: only what it goes through counts.
                val fromY = if (floorPiece) f.y else floor(m.min.y).toInt()
                for (x in floor(m.min.x).toInt()..floor(m.max.x - 1e-6).toInt())
                    for (y in max(fromY, floor(m.min.y).toInt())..floor(m.max.y - 1e-6).toInt())
                        for (z in floor(m.min.z).toInt()..floor(m.max.z - 1e-6).toInt())
                            if (blocking(x, y, z)) blocks += BlockVector3.at(x, y, z) to boxes(grid.shape(x, y, z), x, y, z)
                val (depth, where) = deepest(m.solids, blocks)
                if (where != null && depth >= if (floorPiece) 0.1 else 0.2) {
                    val count = blocks.count { (_, b) -> b.any { bs -> m.solids.any { it.near(bs, TOUCH) && it.depth(bs) >= 0.1 } } }
                    val away = away(m, where)
                    issues += Issue(
                        "embedded", if (depth >= 0.25) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z,
                        "${f.id}'s model goes ${"%.2f".format(depth)} into ${Blocks.id(grid.type(where.x(), where.y(), where.z()))} at ${Box.fmt(where)}" +
                            (if (count > 1) " (and ${count - 1} more block${if (count == 2) "" else "s"})" else ""),
                        "move it ${"%.1f".format(depth + 0.05)} $away, turn it, or clear the block", depth * 10 + count,
                    )
                }
            }
            if (!floorPiece || "wall" in f.surfaces) continue
            val own = f.cells.map { Checks.cellKey(it.x(), it.y(), it.z()) }.toSet()
            for (c in f.cells) {
                fun wall(dx: Int, dz: Int) = blocking(c.x() + dx, c.y(), c.z() + dz) && grid.shape(c.x() + dx, c.y(), c.z() + dz).full
                val walls = SIDES.count { (dx, dz) -> wall(dx, dz) }
                // Closed all round by blocks and its own cells (a cell in a niche opens onto the room).
                val closed = SIDES.all { (dx, dz) -> wall(dx, dz) || Checks.cellKey(c.x() + dx, c.y(), c.z() + dz) in own }
                if (walls < 3 || !closed || !blocking(c.x(), c.y() + 1, c.z())) continue
                val around = SIDES.mapNotNull { (dx, dz) -> grid.type(c.x() + dx, c.y(), c.z() + dz).takeIf { blocking(c.x() + dx, c.y(), c.z() + dz) } }
                    .groupingBy { Blocks.id(it) }.eachCount().maxByOrNull { it.value }?.key
                issues += Issue(
                    "embedded", if (m != null) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z,
                    "${f.id}'s collision cell ${Box.fmt(c)} is walled in by blocks on $walls sides and above ($around): it was put into a wall or a planter, " +
                        "a block replaced by its cell",
                    "move it out into the open and put the block back", 5.0,
                )
                break
            }
        }
    }

    /** Which way [m] leaves the block at [b]: from the block's centre toward the model's. */
    private fun away(m: Baked, b: BlockVector3): String {
        val dx = (m.min.x + m.max.x) / 2 - (b.x() + 0.5)
        val dz = (m.min.z + m.max.z) / 2 - (b.z() + 0.5)
        return if (kotlin.math.abs(dx) >= kotlin.math.abs(dz)) (if (dx > 0) "east" else "west") else (if (dz > 0) "south" else "north")
    }
}
