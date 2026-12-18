package games.qore.foreman.server.world

import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Material
import org.bukkit.block.data.type.Slab
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Contact tests for things the volume checks cannot see. A collision block need not reach the drawn tabletop,
 * and two pictures can share a plane without sharing any volume. Coordinates here are baked world coordinates. */
object FinishChecks {
    private fun span(a: Double, b: Double, c: Double, d: Double) = min(b, d) - max(a, c)
    private fun cells(a: Double, b: Double) = floor(a + 1e-5).toInt()..floor(b - 1e-5).toInt()
    private class Sheet(val x: Boolean, val plane: Double, val left: Double, val right: Double,
                        val bottom: Double, val top: Double, val piece: Furniture.Placed)

    internal fun footHeight(solids: List<Solid>, column: Solid, base: Double): Double =
        solids.asSequence().filter { it.min.y < base && it.depth(column) > 0.005 }.minOfOrNull { it.min.y } ?: base

    /** Surface under a foot, ignoring fittings elsewhere on a bench (a vice may be above the tabletop). */
    internal fun supportTop(feet: List<Solid>, surface: List<Solid>): Double? =
        surface.filter { s -> feet.any { foot ->
            span(foot.min.x, foot.max.x, s.min.x, s.max.x) > 0.01 &&
                span(foot.min.z, foot.max.z, s.min.z, s.max.z) > 0.01
        } }.maxOfOrNull { it.max.y }

    /** Area masked by a wall fitting touching this plane, projected onto the picture. */
    internal fun covered(x: Boolean, plane: Double, left: Double, right: Double, bottom: Double, top: Double,
                         box: Solid): Double {
        val a = box.min
        val b = box.max
        if (plane < (if (x) a.x else a.z) - 0.04 || plane > (if (x) b.x else b.z) + 0.04) return 0.0
        val width = if (x) span(left, right, a.z, b.z) else span(left, right, a.x, b.x)
        return width.coerceAtLeast(0.0) * span(bottom, top, a.y, b.y).coerceAtLeast(0.0)
    }

    fun check(grid: Grid, pieces: List<Furniture.Placed>, visuals: Map<UUID, Baked>, issues: MutableList<Issue>) {
        val sheets = mutableListOf<Sheet>()
        val wall = pieces.filter { "wall" in it.surfaces }
        val bases = pieces.groupBy { it.y }
        for (f in pieces) {
            val v = visuals[f.entity] ?: continue
            if (v.empty) continue
            val l = v.min
            val h = v.max
            fun report(reason: String, error: Boolean = false) {
                issues += Issue("furniture", if (error) Severity.ERROR else Severity.WARNING, f.x, f.y, f.z, "${f.id} $reason")
            }

            if ("wall" in f.surfaces && min(h.x - l.x, h.z - l.z) <= 0.09 && h.y - l.y >= 0.2) {
                val x = h.x - l.x < h.z - l.z
                val p = if (x) (h.x + l.x) / 2 else (h.z + l.z) / 2
                val u = if (x) l.z else l.x
                val w = if (x) h.z else h.x
                for (s in sheets) {
                    if (s.x != x || abs(s.plane - p) > 0.07) continue
                    // Adjacent walls have opposite outward normals. They can share an edge.
                    if (abs((f.yaw - s.piece.yaw) % 360f) in 90f..270f) continue
                    val area = span(u, w, s.left, s.right).coerceAtLeast(0.0) *
                        span(l.y, h.y, s.bottom, s.top).coerceAtLeast(0.0)
                    if (area > 0.025) report("covers the same wall as ${s.piece.id} over ${"%.2f".format(area)} square blocks", true)
                }
                sheets += Sheet(x, p, u, w, l.y, h.y, f)
                // A lamp or switch mounted over a poster can hide lettering without intersecting a solid.
                for (g in wall) {
                    if (g === f || abs((f.yaw - g.yaw) % 360f) in 90f..270f) continue
                    val other = visuals[g.entity] ?: continue
                    if (other.empty || min(other.max.x - other.min.x, other.max.z - other.min.z) <= 0.09) continue
                    if (other.solids.any { covered(x, p, u, w, l.y, h.y, it) > 0.025 })
                        report("shares its wall face with ${g.id} at [${g.x}, ${g.y}, ${g.z}]. Check for obscured art")
                }
                // Test the room side, even if the picture itself is a zero-thickness face.
                val normal = if ((if (x) f.x else f.z) + 0.5 > p) 1 else -1
                val front = floor(p + normal * 0.04).toInt()
                var hidden = 0.0
                for (i in cells(u, w)) for (j in cells(l.y, h.y)) {
                    val a = if (x) front else i
                    val b = if (x) i else front
                    if (grid.inside(a, j, b) && grid.shape(a, j, b).full && grid.type(a, j, b) != Material.BARRIER)
                        hidden += span(i.toDouble(), i + 1.0, u, w) * span(j.toDouble(), j + 1.0, l.y, h.y)
                }
                if (hidden > 0.03) report("is hidden behind masonry over ${"%.2f".format(hidden)} square blocks", true)
            }

            if (f.seat && h.y - f.y > 1.15 && f.cells.isNotEmpty() &&
                f.cells.all { c -> c.y() == f.y && grid.shape(c.x(), c.y(), c.z()).boxes.all { it.maxY <= 0.6 } })
                report("has a tall back but only seat-height collision. Check the rear approach")

            // An invisible bottom slab still culls the entire top of the block below it.
            if (f.cells.any { c ->
                    val x = c.x()
                    val y = c.y()
                    val z = c.z()
                    if (!grid.inside(x, y, z) || !grid.shape(x, y - 1, z).full) return@any false
                    val slab = grid.data(x, y, z) as? Slab ?: return@any false
                    slab.type == Slab.Type.BOTTOM && Models.block(slab).empty &&
                        (l.x > x + .02 || h.x < x + .98 || l.z > z + .02 || h.z < z + .98) &&
                        !Models.block(grid.data(x, y - 1, z)).empty
                }) report("uses a hidden bottom slab that can erase the visible floor face. Check from above")

            if ("floor" !in f.surfaces || abs(l.y - f.y) > 0.08) continue
            // The lowest elements may be flat sheets or narrow feet. Find the highest visible contact
            // below any of them rather than trusting a full-block hitbox or the bounding box of a chair.
            val feet = v.solids.filter { it.min.y <= l.y + 0.02 }
            var top = Double.NEGATIVE_INFINITY
            var support = ""
            if (feet.isEmpty()) continue
            for (g in bases[f.y - 1].orEmpty()) {
                val table = visuals[g.entity] ?: continue
                if (table.empty || table.max.y < l.y - 0.5) continue
                if (span(l.x, h.x, table.min.x, table.max.x) < 0.02 || span(l.z, h.z, table.min.z, table.max.z) < 0.02) continue
                val surface = supportTop(feet, table.solids) ?: continue
                if (surface > top) {
                    top = surface
                    support = g.id
                }
            }
            if (top.isFinite() && l.y - top > 0.025 && cells(l.x, h.x).none { x ->
                cells(l.z, h.z).any { z -> grid.shape(x, f.y - 1, z).full && grid.type(x, f.y - 1, z) != Material.BARRIER }
            }) report("floats ${"%.3f".format(l.y - top)} above the visible surface of $support", true)
        }
    }
}
