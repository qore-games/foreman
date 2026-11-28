package games.qore.foreman.server.world

import org.joml.Matrix4d
import org.joml.Vector3d
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The box of a model element where the model puts it: [origin] one corner, [a], [b] and [c] its three edges (turned,
 * scaled, sheared by the transforms on the way). An edge may be zero: a plane, the way models draw a sheet or a sign.
 */
class Solid(val origin: Vector3d, val a: Vector3d, val b: Vector3d, val c: Vector3d) {
    val min = Vector3d(Double.MAX_VALUE)
    val max = Vector3d(-Double.MAX_VALUE)
    private val center = Vector3d(origin).fma(0.5, a).fma(0.5, b).fma(0.5, c)

    init {
        for (i in 0..7) {
            val p = Vector3d(origin)
            if (i and 1 != 0) p.add(a)
            if (i and 2 != 0) p.add(b)
            if (i and 4 != 0) p.add(c)
            min.min(p)
            max.max(p)
        }
    }

    fun transformed(m: Matrix4d) = Solid(
        m.transformPosition(Vector3d(origin)), m.transformDirection(Vector3d(a)), m.transformDirection(Vector3d(b)), m.transformDirection(Vector3d(c)),
    )

    /** Its bounds and [o]'s overlap by more than [by] on every axis. */
    fun near(o: Solid, by: Double = 0.0) = near(o.min, o.max, by)

    fun near(lo: Vector3d, hi: Vector3d, by: Double = 0.0) =
        min.x < hi.x - by && lo.x < max.x - by && min.y < hi.y - by && lo.y < max.y - by && min.z < hi.z - by && lo.z < max.z - by

    /**
     * How far it and [o] go into each other: the shortest move that parts them (separating axes: the faces of both and
     * the crosses of their edges), 0 when they only touch or are apart.
     */
    fun depth(o: Solid): Double {
        if (!near(o)) return 0.0
        val mine = arrayOf(a, b, c)
        val theirs = arrayOf(o.a, o.b, o.c)
        var best = Double.MAX_VALUE
        val axis = Vector3d()
        fun test(): Boolean {
            val length = axis.length()
            if (length < 1e-9) return true
            axis.div(length)
            val ra = (abs(a.dot(axis)) + abs(b.dot(axis)) + abs(c.dot(axis))) / 2
            val rb = (abs(o.a.dot(axis)) + abs(o.b.dot(axis)) + abs(o.c.dot(axis))) / 2
            val ca = center.dot(axis)
            val cb = o.center.dot(axis)
            val d = min(ca + ra - (cb - rb), cb + rb - (ca - ra))
            if (d <= 1e-9) return false
            best = min(best, d)
            return true
        }
        for (edges in arrayOf(mine, theirs)) for (i in 0..2) {
            edges[i].cross(edges[(i + 1) % 3], axis)
            // A plane's two zero normals: its own normal comes from its two real edges.
            if (axis.lengthSquared() < 1e-18 * max(1e-12, edges[i].lengthSquared() * edges[(i + 1) % 3].lengthSquared())) continue
            if (!test()) return 0.0
        }
        for (e in mine) for (f in theirs) {
            e.cross(f, axis)
            // Parallel edges: the faces' axes cover them.
            if (axis.lengthSquared() < 1e-12 * e.lengthSquared() * f.lengthSquared()) continue
            if (!test()) return 0.0
        }
        return if (best == Double.MAX_VALUE) 0.0 else best
    }

    /** [p] is inside it, at least [margin] from its faces (along its edges); never in a plane. */
    fun contains(p: Vector3d, margin: Double = 0.0): Boolean {
        if (p.x < min.x || p.y < min.y || p.z < min.z || p.x > max.x || p.y > max.y || p.z > max.z) return false
        val m = org.joml.Matrix3d(a, b, c)
        if (abs(m.determinant()) < 1e-12) return false
        val local = m.invert().transform(Vector3d(p).sub(origin))
        val edges = arrayOf(a, b, c)
        for (i in 0..2) {
            val inset = margin / edges[i].length()
            if (local[i] < inset || local[i] > 1 - inset) return false
        }
        return true
    }

    companion object {
        /** The box [from]..[to] along the axes. */
        fun box(from: Vector3d, to: Vector3d) =
            Solid(Vector3d(from), Vector3d(to.x - from.x, 0.0, 0.0), Vector3d(0.0, to.y - from.y, 0.0), Vector3d(0.0, 0.0, to.z - from.z))

        fun box(x0: Double, y0: Double, z0: Double, x1: Double, y1: Double, z1: Double) = box(Vector3d(x0, y0, z0), Vector3d(x1, y1, z1))
    }
}
