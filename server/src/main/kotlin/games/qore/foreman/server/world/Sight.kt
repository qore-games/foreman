package games.qore.foreman.server.world

import games.qore.foreman.server.world.Checks.Issue
import games.qore.foreman.server.world.Checks.Severity
import org.bukkit.Material
import org.bukkit.Tag
import org.joml.Vector3d
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * What players see from where they stand: how much of a hero piece (a landmark, a showcase) the things in front of it
 * hide (`occlusion`), and how wide groups of things (the cells along a hall's wall) and the gaps between them look
 * (`spacing`): rays from the eye through the blocks and every [Scene] piece, ModelEngine models included.
 */
object Sight {
    /** A viewpoint: an [eye], the Minecraft [yaw] it faces (0 south, 180 north; null: any) and its horizontal [fov]. */
    class View(val label: String, val eye: Vector3d, val yaw: Double?, val fov: Double = 110.0)

    /** What a target is: everything in a box (or a [Group]'s outline), or pieces (by `what` glob, near a point). */
    class Target(val label: String, val lo: Vector3d?, val hi: Vector3d?, val pieces: List<Scene.Piece>, val group: Group? = null)

    /** A block the eye sees through. */
    fun seeThrough(m: Material) = m.isAir || Blocks.isLiquid(m) || m == Material.BARRIER || m == Material.LIGHT || m == Material.STRUCTURE_VOID ||
        Tag.IMPERMEABLE.isTagged(m) || m.name.endsWith("_PANE") || m == Material.IRON_BARS || m.name.endsWith("CHAIN")

    /** The first thing a ray meets: a piece (by index) or a block. */
    class Hit(val t: Double, val piece: Int?, val block: Material?, val x: Int, val y: Int, val z: Int)

    /** Rays through [grid]'s blocks and the [index]'s pieces. */
    class Caster(val grid: Grid, val index: SceneChecks.Index) {
        private val rays = index.pieces.map { p -> p.solids.map { RaySolid(it) } }
        private val shown = HashMap<org.bukkit.block.data.BlockData, Boolean>()

        private fun drawn(x: Int, y: Int, z: Int): Boolean {
            val d = grid.data(x, y, z)
            return shown.getOrPut(d) { !Models.block(d).empty }
        }

        /** The first hit from [from] along the unit [dir] within [max] blocks, leaving out the pieces [skip] says. */
        fun cast(from: Vector3d, dir: Vector3d, max: Double, skip: (Int) -> Boolean = { false }): Hit? {
            var best: Hit? = null
            val tested = HashSet<Int>()
            fun pieces(list: Collection<Int>) {
                for (i in list) {
                    if (!tested.add(i) || skip(i)) continue
                    for (r in rays[i]) {
                        val t = r.hit(from, dir, best?.t ?: max) ?: continue
                        if (best == null || t < best!!.t) best = Hit(t, i, null, 0, 0, 0)
                    }
                }
            }
            pieces(index.huge)
            // Voxel walk (Amanatides & Woo).
            var x = floor(from.x).toInt(); var y = floor(from.y).toInt(); var z = floor(from.z).toInt()
            val sx = if (dir.x > 0) 1 else -1; val sy = if (dir.y > 0) 1 else -1; val sz = if (dir.z > 0) 1 else -1
            fun next(p: Double, d: Double, c: Int) = if (abs(d) < 1e-12) Double.MAX_VALUE else ((if (d > 0) c + 1.0 else c.toDouble()) - p) / d
            var tx = next(from.x, dir.x, x); var ty = next(from.y, dir.y, y); var tz = next(from.z, dir.z, z)
            val dx = if (abs(dir.x) < 1e-12) Double.MAX_VALUE else abs(1 / dir.x)
            val dy = if (abs(dir.y) < 1e-12) Double.MAX_VALUE else abs(1 / dir.y)
            val dz = if (abs(dir.z) < 1e-12) Double.MAX_VALUE else abs(1 / dir.z)
            var t = 0.0
            while (t <= max && (best == null || t <= best!!.t)) {
                pieces(index.at(x, y, z))
                if (grid.inside(x, y, z)) {
                    val m = grid.type(x, y, z)
                    if (!seeThrough(m) && drawn(x, y, z)) {
                        val boxes = grid.shape(x, y, z).boxes.ifEmpty { if (m.isOccluding) listOf(org.bukkit.util.BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)) else emptyList() }
                        for (b in boxes) {
                            val h = RaySolid(Solid.box(x + b.minX, y + b.minY, z + b.minZ, x + b.maxX, y + b.maxY, z + b.maxZ)).hit(from, dir, best?.t ?: max) ?: continue
                            if (best == null || h < best!!.t) best = Hit(h, null, m, x, y, z)
                        }
                    }
                } else if (t > 2) break
                if (tx < ty && tx < tz) { x += sx; t = tx; tx += dx } else if (ty < tz) { y += sy; t = ty; ty += dy } else { z += sz; t = tz; tz += dz }
            }
            return best
        }
    }

    /** Degrees clockwise from north of the horizontal direction ([dx], [dz]). */
    fun bearing(dx: Double, dz: Double) = Math.toDegrees(atan2(dx, -dz))

    /** [a] - [b] in -180..180. */
    fun turn(a: Double, b: Double): Double = ((a - b) % 360 + 540) % 360 - 180

    /** The bearing a Minecraft [yaw] faces. */
    fun yawBearing(yaw: Double) = (yaw + 180) % 360

    private fun fmt(v: Vector3d) = "[%.1f, %.1f, %.1f]".format(v.x, v.y, v.z)

    private fun corners(lo: Vector3d, hi: Vector3d) = (0..7).map { i -> Vector3d(if (i and 1 != 0) hi.x else lo.x, if (i and 2 != 0) hi.y else lo.y, if (i and 4 != 0) hi.z else lo.z) }

    // ---- Occlusion ------------------------------------------------------------------------------------------------

    /**
     * From each view, how much of each target the things in front of it hide: rays over the target's angular extent;
     * a ray counts where it meets the target (a box: something inside it), hidden when something else comes first.
     * [notes] gets every view and target's numbers; [issues] what hides 10% or more.
     */
    fun occlusion(caster: Caster, views: List<View>, targets: List<Target>, issues: MutableList<Issue>, notes: MutableList<String>) {
        val pieces = caster.index.pieces
        val position = HashMap<Scene.Piece, Int>()
        pieces.forEachIndexed { i, p -> position[p] = i }
        for (view in views) for (target in targets) {
            val mine = target.pieces.mapNotNull { position[it] }.toSet()
            val (lo, hi) = if (target.lo != null) target.lo to target.hi!! else {
                if (mine.isEmpty()) { notes += "occlusion: ${target.label} matches no piece in the area"; continue }
                target.pieces.fold(Vector3d(Double.MAX_VALUE)) { a, p -> a.min(p.min) } to target.pieces.fold(Vector3d(-Double.MAX_VALUE)) { a, p -> a.max(p.max) }
            }
            val eye = view.eye
            val center = Vector3d(lo).add(hi).mul(0.5)
            val axis = bearing(center.x - eye.x, center.z - eye.z)
            val cs = corners(lo, hi)
            val az = cs.map { turn(bearing(it.x - eye.x, it.z - eye.z), axis) }
            val el = cs.map { Math.toDegrees(atan2(it.y - eye.y, hypot(it.x - eye.x, it.z - eye.z))) }
            val (a0, a1) = az.min() to az.max()
            val (e0, e1) = el.min() to el.max()
            val outside = view.yaw?.let { yaw -> abs(turn(axis, yawBearing(yaw))) - (a1 - a0) / 2 > view.fov / 2 } ?: false
            val far = cs.maxOf { it.distance(eye) } + 2
            val boxRay = RaySolid(Solid.box(lo, hi))
            val targetRays = target.pieces.flatMap { p -> p.solids.map { RaySolid(it) } }
            val by = LinkedHashMap<String, MutableList<Hit>>()
            var seen = 0
            var hidden = 0
            val n = 36
            for (i in 0 until n) for (j in 0 until n) {
                val a = Math.toRadians(axis + a0 + (a1 - a0) * (i + 0.5) / n)
                val e = Math.toRadians(e0 + (e1 - e0) * (j + 0.5) / n)
                val dir = Vector3d(sin(a) * cos(e), sin(e), -cos(a) * cos(e))
                // Where the ray meets the target, then what it meets first.
                val hit = if (target.lo != null) {
                    var box = boxRay.hit(eye, dir, far) ?: continue
                    // In an outline: where the ray first comes into it.
                    target.group?.let { g ->
                        while (box < far && !g.contains(Vector3d(eye).fma(box, dir))) box += 0.25
                        if (box >= far) continue
                    }
                    val h = caster.cast(eye, dir, far) ?: continue
                    if (h.t >= box - 0.02) {
                        val p = Vector3d(eye).fma(h.t + 0.01, dir)
                        if (target.group?.contains(p) ?: inBox(p, lo, hi, 0.02)) seen++
                        continue
                    }
                    h
                } else {
                    val at = targetRays.mapNotNull { it.hit(eye, dir, far) }.minOrNull() ?: continue
                    val h = caster.cast(eye, dir, at + 0.01)
                    if (h == null || h.piece in mine) { seen++; continue }
                    h
                }
                hidden++
                val key = hit.piece?.let { pieces[it].label } ?: "blocks ${Blocks.id(hit.block!!)}"
                by.getOrPut(key) { ArrayList() } += hit
            }
            val total = seen + hidden
            if (total == 0) { notes += "occlusion: from ${view.label}, ${target.label} shows nothing (empty, or out of the area read)"; continue }
            val share = hidden * 100.0 / total
            val worst = by.entries.sortedByDescending { it.value.size }
            val parts = worst.take(4).joinToString(", ") { (label, hits) ->
                val at = if (hits[0].piece != null) pieces[hits[0].piece!!].at() else {
                    val xs = hits.map { it.x }; val ys = hits.map { it.y }; val zs = hits.map { it.z }
                    "x ${xs.min()}..${xs.max()} y ${ys.min()}..${ys.max()} z ${zs.min()}..${zs.max()}"
                }
                "${(hits.size * 100.0 / total).roundToInt()}% by $label at $at"
            }
            notes += "occlusion: from ${view.label} ${fmt(eye)}, ${target.label} is ${share.roundToInt()}% hidden ($hidden of $total rays)" +
                (if (parts.isNotEmpty()) ": $parts" else "") + (if (outside) "; it is outside the view's ${view.fov.roundToInt()}° facing yaw ${view.yaw!!.roundToInt()}" else "")
            if (share < 10) continue
            val (label, hits) = worst.first()
            val h = hits[0]
            val at = h.piece?.let { pieces[it].center } ?: Vector3d(h.x + 0.5, h.y + 0.5, h.z + 0.5)
            issues += Issue(
                "occlusion", if (share >= 30) Severity.ERROR else Severity.WARNING, floor(at.x).toInt(), floor(at.y).toInt(), floor(at.z).toInt(),
                "From ${view.label} ${fmt(eye)}, ${target.label} is ${share.roundToInt()}% hidden: $parts",
                "move $label out of the line from the eye to ${target.label} (aside, lower, or behind it), shrink it, or frame the view another way",
                share,
            )
        }
    }

    private fun inBox(p: Vector3d, lo: Vector3d, hi: Vector3d, by: Double) =
        p.x >= lo.x - by && p.x <= hi.x + by && p.y >= lo.y - by && p.y <= hi.y + by && p.z >= lo.z - by && p.z <= hi.z + by

    // ---- Spacing --------------------------------------------------------------------------------------------------

    /**
     * A group of things seen together (a cell, a booth): what stands in its box, or in its [outline] (x, z corners of
     * a polygon: a cell on a diagonal wall) between the box's heights.
     */
    class Group(val label: String, val lo: Vector3d, val hi: Vector3d, val outline: List<DoubleArray>? = null) {
        fun contains(p: Vector3d): Boolean {
            if (!inBox(p, lo, hi, 0.01)) return false
            val o = outline ?: return true
            var inside = false
            var j = o.size - 1
            for (i in o.indices) {
                val (xi, zi) = o[i][0] to o[i][1]
                val (xj, zj) = o[j][0] to o[j][1]
                if ((zi > p.z) != (zj > p.z) && p.x < (xj - xi) * (p.z - zi) / (zj - zi) + xi) inside = !inside
                j = i
            }
            return inside
        }
    }

    /**
     * From each view, the angular extent of each group as seen (rays swept across them: what the eye meets first in a
     * group, above the viewer's floor, [above]) and the angular gaps between neighbours, left to right: unequal gaps
     * are a finding, with the blocks to move.
     */
    fun spacing(caster: Caster, views: List<View>, groups: List<Group>, above: Double?, issues: MutableList<Issue>, notes: MutableList<String>, ignore: List<String> = emptyList()) {
        for (view in views) {
            val eye = view.eye
            val floorY = above ?: (eye.y - 1.62 + 0.25)
            val forward = view.yaw?.let { yawBearing(it) } ?: groups.map { g -> Vector3d(g.lo).add(g.hi).mul(0.5) }
                .let { cs -> bearing(cs.sumOf { it.x - eye.x }, cs.sumOf { it.z - eye.z }) }
            val cs = groups.flatMap { corners(it.lo, it.hi) }
            val a0 = cs.minOf { turn(bearing(it.x - eye.x, it.z - eye.z), forward) } - 2
            val a1 = cs.maxOf { turn(bearing(it.x - eye.x, it.z - eye.z), forward) } + 2
            val e0 = max(-30.0, cs.minOf { Math.toDegrees(atan2(max(it.y, floorY) - eye.y, hypot(it.x - eye.x, it.z - eye.z))) })
            val e1 = min(60.0, cs.maxOf { Math.toDegrees(atan2(it.y - eye.y, hypot(it.x - eye.x, it.z - eye.z))) })
            val far = cs.maxOf { it.distance(eye) } + 2
            val left = DoubleArray(groups.size) { Double.MAX_VALUE }
            val right = DoubleArray(groups.size) { -Double.MAX_VALUE }
            val leftAt = arrayOfNulls<Vector3d>(groups.size)
            val rightAt = arrayOfNulls<Vector3d>(groups.size)
            val step = 0.25
            var a = a0
            while (a <= a1) {
                val rad = Math.toRadians(forward + a)
                for (j in 0 until 24) {
                    val e = Math.toRadians(e0 + (e1 - e0) * (j + 0.5) / 24)
                    val dir = Vector3d(sin(rad) * cos(e), sin(e), -cos(rad) * cos(e))
                    val hit = caster.cast(eye, dir, far) ?: continue
                    val p = Vector3d(eye).fma(hit.t + 0.01, dir)
                    if (p.y <= floorY) continue
                    // The plain wall between the groups (its blocks and panels) is the gap, wherever it is.
                    val what = hit.piece?.let { caster.index.pieces[it].what } ?: hit.block?.key?.key
                    if (what != null && ignore.isNotEmpty() && Scene.matches(what, ignore)) continue
                    val g = groups.indexOfFirst { it.contains(p) }
                    if (g < 0) continue
                    if (a < left[g]) { left[g] = a; leftAt[g] = p }
                    if (a > right[g]) { right[g] = a; rightAt[g] = p }
                }
                a += step
            }
            class Extent(val g: Group, val left: Double, val right: Double, val leftAt: Vector3d, val rightAt: Vector3d)
            val extents = groups.indices.filter { leftAt[it] != null }.map { Extent(groups[it], left[it], right[it], leftAt[it]!!, rightAt[it]!!) }
                .sortedBy { (it.left + it.right) / 2 }
            val unseen = groups.indices.filter { leftAt[it] == null }.map { groups[it].label }
            if (unseen.isNotEmpty()) notes += "spacing: from ${view.label}, nothing of ${unseen.joinToString(", ")} is seen"
            if (extents.size < 2) continue
            val line = extents.joinToString("; ") { "${it.g.label} %.1f°..%.1f° (%.1f° wide)".format(it.left, it.right, it.right - it.left) }
            class Gap(val a: Extent, val b: Extent, val degrees: Double, val blocks: Double, val at: Vector3d)
            val gaps = extents.zipWithNext().map { (a, b) ->
                val deg = b.left - a.right
                // In blocks across the line of sight, at the nearer of the two edges.
                val d = min(hypot(a.rightAt.x - eye.x, a.rightAt.z - eye.z), hypot(b.leftAt.x - eye.x, b.leftAt.z - eye.z))
                Gap(a, b, deg, Math.toRadians(deg) * d, Vector3d(a.rightAt).add(b.leftAt).mul(0.5))
            }
            val gapLine = gaps.joinToString("; ") { "${it.a.g.label} | ${it.b.g.label} %.1f° (%.1f blocks across at the nearer edge)".format(it.degrees, it.blocks) }
            notes += "spacing: from ${view.label} ${fmt(eye)} (0° = bearing %.0f°, + to the right): $line. Gaps: $gapLine".format(forward)
            if (gaps.size < 2) continue
            val mean = gaps.sumOf { it.degrees } / gaps.size
            val wide = gaps.maxBy { it.degrees }
            val narrow = gaps.minBy { it.degrees }
            val spread = wide.degrees - narrow.degrees
            if (spread < max(1.5, abs(mean) * 0.2)) continue
            val ratio = if (narrow.degrees > 0.1) wide.degrees / narrow.degrees else Double.MAX_VALUE
            val fixes = gaps.filter { abs(it.degrees - mean) >= 0.75 }.joinToString("; ") { g ->
                val blocks = Math.toRadians(mean - g.degrees) * hypot(g.at.x - eye.x, g.at.z - eye.z)
                "${g.a.g.label} | ${g.b.g.label} ${if (blocks > 0) "wider" else "narrower"} by ~%.1f blocks".format(abs(blocks))
            }
            issues += Issue(
                "spacing", if (ratio >= 1.6) Severity.ERROR else Severity.WARNING, floor(wide.at.x).toInt(), floor(wide.at.y).toInt(), floor(wide.at.z).toInt(),
                "From ${view.label} the gaps between groups look unequal: ${wide.a.g.label} | ${wide.b.g.label} %.1f° vs ${narrow.a.g.label} | ${narrow.b.g.label} %.1f° (mean %.1f°; %s)"
                    .format(wide.degrees, narrow.degrees, mean, gapLine),
                "even them out as seen from there (equal along the wall is not equal from the arrival): $fixes; or pull in what stands out in front of the facades (props, towers) that widens a group",
                spread,
            )
        }
    }
}
