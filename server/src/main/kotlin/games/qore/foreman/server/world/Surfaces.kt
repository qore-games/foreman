package games.qore.foreman.server.world

import kotlin.math.abs
import kotlin.math.max

/**
 * The `surface` check: the ground's top blocks against the slope they are on. Each column's top (plants, leaves and
 * logs skipped) is flat (its four neighbours at its height), gentle (1-block steps) or steep (2 or more); the blocks a
 * drop of 2 or more bares on a column's side are vertical faces. [Rule]s say which blocks a slope wants or refuses
 * (stone on flat tops where grass is expected, grass on vertical faces); without rules a natural preset reads the
 * ground around: rock bared on flat tops among soil, and grass blocks under a drop's top as its vertical face. Findings come grouped by
 * 8 x 8 columns. Plain values: [Site] is what it needs of the world.
 */
object Surfaces {
    enum class Slope { FLAT, GENTLE, STEEP, VERTICAL }

    /**
     * Blocks a [slope] (null: any) [allow]s (anything else found) or [deny]s, on natural ground only when [natural];
     * [label] names it in findings.
     */
    class Rule(val slope: Slope?, val allow: ((String) -> Boolean)?, val deny: ((String) -> Boolean)?, val natural: Boolean, val label: String) {
        fun breaks(id: String) = (allow != null && !allow(id)) || (deny != null && deny(id))
    }

    interface Site {
        /** The y of column ([x], [z])'s ground top (plants, leaves, logs and snow layers skipped), null under water or none. */
        fun top(x: Int, z: Int): Int?

        /** The id of the block at [x], [y], [z] (`stone`, `grass_block`). */
        fun block(x: Int, y: Int, z: Int): String

        /** It is natural ground (terrain), not a build. */
        fun natural(id: String): Boolean
    }

    class Finding(val x: Int, val y: Int, val z: Int, val rule: String, val count: Int, val text: String, val hint: String)

    private val SIDES = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /** The slope of column ([x], [z]) at [top]: the largest step to a neighbour's top. */
    fun slope(site: Site, x: Int, z: Int, top: Int): Slope {
        var step = 0
        for ((dx, dz) in SIDES) site.top(x + dx, z + dz)?.let { step = max(step, abs(it - top)) }
        return when { step == 0 -> Slope.FLAT; step == 1 -> Slope.GENTLE; else -> Slope.STEEP }
    }

    /** The rules of the natural preset, with what is a grass top and rock. */
    fun natural(grass: (String) -> Boolean, rock: (String) -> Boolean) = listOf(
        Rule(Slope.FLAT, null, rock, true, "rock bared on flat ground"),
        Rule(Slope.VERTICAL, null, grass, true, "grass on a vertical face"),
    )

    /**
     * The findings of [rules] over columns [x0]..[x1], [z0]..[z1]. With [soil] and [rock] (the natural preset), rock on a
     * flat top counts only where most flat tops around (6 blocks) are soil.
     */
    fun check(site: Site, x0: Int, z0: Int, x1: Int, z1: Int, rules: List<Rule>, soil: ((String) -> Boolean)? = null): List<Finding> {
        class Hit(val x: Int, val y: Int, val z: Int, val id: String)
        val hits = HashMap<Pair<Rule, Long>, MutableList<Hit>>()
        fun hit(rule: Rule, x: Int, y: Int, z: Int, id: String) {
            hits.getOrPut(rule to ((x shr 3).toLong() shl 32 or ((z shr 3).toLong() and 0xffffffffL))) { ArrayList() } += Hit(x, y, z, id)
        }
        val flatSoil = HashMap<Long, Boolean>()
        fun soilAround(x: Int, z: Int): Boolean {
            if (soil == null) return true
            var s = 0
            var all = 0
            for (dx in -6..6 step 2) for (dz in -6..6 step 2) {
                val t = site.top(x + dx, z + dz) ?: continue
                if (slope(site, x + dx, z + dz, t) != Slope.FLAT) continue
                val id = site.block(x + dx, t, z + dz)
                if (!site.natural(id)) continue
                all++
                if (flatSoil.getOrPut((x + dx).toLong() shl 32 or ((z + dz).toLong() and 0xffffffffL)) { soil(id) }) s++
            }
            return all >= 4 && s * 10 >= all * 6
        }
        for (x in x0..x1) for (z in z0..z1) {
            val top = site.top(x, z) ?: continue
            val id = site.block(x, top, z)
            val slope = slope(site, x, z, top)
            for (rule in rules) {
                if (rule.slope == Slope.VERTICAL || (rule.slope != null && rule.slope != slope)) continue
                if (rule.natural && !site.natural(id)) continue
                if (rule.breaks(id) && (rule.slope != Slope.FLAT || soilAround(x, z))) hit(rule, x, top, z, id)
            }
            // Vertical faces: what a lower neighbour bares on this column's side, 2 or more below its top.
            val faces = rules.filter { it.slope == Slope.VERTICAL || it.slope == null }
            if (faces.isEmpty()) continue
            var low = top
            for ((dx, dz) in SIDES) site.top(x + dx, z + dz)?.let { low = minOf(low, it) }
            if (top - low < 2) continue
            for (y in low + 1 until top) {
                val face = site.block(x, y, z)
                for (rule in faces) {
                    if (rule.natural && !site.natural(face)) continue
                    if (rule.breaks(face)) hit(rule, x, y, z, face)
                }
            }
        }
        return hits.map { (k, list) ->
            val rule = k.first
            val first = list.first()
            val ids = list.groupingBy { it.id }.eachCount().entries.sortedByDescending { it.value }.take(3).joinToString(", ") { "${it.key} ${it.value}" }
            Finding(
                first.x, first.y, first.z, rule.label, list.size,
                "${rule.label}: ${list.size} block${if (list.size == 1) "" else "s"} ($ids) in x ${list.minOf { it.x }}..${list.maxOf { it.x }}, z ${list.minOf { it.z }}..${list.maxOf { it.z }}",
                if (rule.slope == Slope.VERTICAL) "dress the face with the slope's own blocks (rock, a retaining wall) or ease the slope" else "repaint the top with the ground the rule expects",
            )
        }
    }
}
