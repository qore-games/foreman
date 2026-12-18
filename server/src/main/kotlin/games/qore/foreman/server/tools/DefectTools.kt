package games.qore.foreman.server.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.api.ForemanTool
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.Tool
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.mcp.ToolResult
import games.qore.foreman.server.mcp.schema
import games.qore.foreman.server.world.Blocks
import games.qore.foreman.server.world.Box
import games.qore.foreman.server.world.Checks
import games.qore.foreman.server.world.DefectGrid
import games.qore.foreman.server.world.Defects
import games.qore.foreman.server.world.Edits
import games.qore.foreman.server.world.Furniture
import games.qore.foreman.server.world.Instance
import games.qore.foreman.server.world.Locks
import games.qore.foreman.server.world.Sync
import org.bukkit.Axis
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Orientable
import kotlin.math.max
import kotlin.math.min

/**
 * Map QA over a whole map: blocks, leaves and trees nothing holds, trunks cut, pasted trees missing blocks, trees going
 * into builds, floor furniture over air. Reads the box chunk by chunk into a byte per block ([DefectGrid]) and searches
 * it off the main thread ([Defects]).
 */
object DefectTools {
    val KINDS = listOf("floating", "floating_leaves", "cut_trees", "trees_in_builds", "floating_displays")

    /** Blocks read at most: a byte each, in memory while the tool runs. */
    private const val MAX_CELLS = 80_000_000L

    fun all(plugin: Foreman) = listOf(
        Tool(
            ForemanTool.FIND_DEFECTS,
            "Map QA for a whole map or district (500x500 and more): finds what a level designer must fix and returns it " +
                "grouped by kind, biggest first, with positions, the block and a short reason. Kinds: floating (groups of " +
                "blocks held by nothing: not joined to the box's bottom layer or the blocks around the box; plants, torches " +
                "and vines that can't stay where they are; sand or gravel over air), floating_leaves (leaves no log nor " +
                "block holds: a cut crown's remains), cut_trees (trees floating, trunks ending in the air under their crown, " +
                "pasted trees missing blocks since their paste), trees_in_builds (logs and leaves touching blocks of builds: " +
                "pasted copies, claims, any non-natural block, named by the copy or claim they belong to; trunks in paving " +
                "and bushes on the ground are fine), floating_displays (floor furniture with air under its base). Leaves " +
                "joined to a log through other leaves (or by a corner) are attached, however far. Start the box at or under " +
                "the ground: its bottom layer holds everything above it. fix=true removes what is safe (floating leaves, " +
                "single floating blocks and plants) as one undo step and lists it. Use it after generating or editing a " +
                "map, before a walk-through.",
            schema {
                vec("from", "A corner (or use area); its y at or under the ground", required = false)
                vec("to", "The opposite corner, above the tallest build or tree", required = false)
                string("area", "A mark to check instead of from/to", required = false)
                strings("kinds", "Subset of: ${KINDS.joinToString(", ")} (default all)", required = false)
                int("limit", "Findings listed per kind, biggest first (default 20, max 500); the summary counts them all", required = false)
                bool("fix", "Also remove what is safe to remove: floating leaves, single floating blocks, plants that can't stay (default false)", required = false)
                enum("format", listOf("text", "json"), "json, for programs: {box, seconds, summary: {<kind>: {findings, blocks, fixable}}, findings: {<kind>: [{at, box?, block, count, reason, fixable, instance?}]}, fixed?, notes}", required = false)
                string("world", "World name", required = false)
            },
        ) { args -> find(plugin, args) },
    )

    /**
     * One thing to fix: where, how big, why. [sample] is the block named in it; [reason] gets that block's id. [blocks]:
     * what fix removes, when it is [fixable].
     */
    private class Finding(
        val kind: String, val at: BlockVector3, val count: Int, val reason: (String) -> String, val sample: BlockVector3 = at,
        val box: Box? = null, val blocks: List<BlockVector3> = emptyList(), val instance: String? = null, val weight: Int = count,
    ) {
        val fixable get() = blocks.isNotEmpty()
    }

    /** A pasted copy in the box, [tree] when its blocks are a tree's. */
    private class Pasted(val instance: Instance, val tree: Boolean)

    /** The box read into the grid: grid coordinates and world coordinates. */
    private class Frame(val box: Box, val grid: DefectGrid) {
        val ox = box.min.x() - 1
        val oy = box.min.y()
        val oz = box.min.z() - 1

        fun at(i: Int): BlockVector3 = BlockVector3.at(ox + grid.x(i), oy + grid.y(i), oz + grid.z(i))

        /** The grid index of a world block inside the box (not the ring), else -1. */
        fun index(x: Int, y: Int, z: Int): Int =
            if (box.contains(x, y, z)) grid.index(x - ox, y - oy, z - oz) else -1

        fun box(min: IntArray, max: IntArray) = Box(
            BlockVector3.at(ox + min[0], oy + min[1], oz + min[2]), BlockVector3.at(ox + max[0], oy + max[1], oz + max[2]),
        )
    }

    private fun find(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val area = QualityTools.area(plugin, args)
        val box = Box(area.min.withY(max(world.minHeight, area.min.y())), area.max.withY(min(world.maxHeight - 1, area.max.y())))
        val cells = (box.sizeX + 2L) * box.sizeY * (box.sizeZ + 2L)
        if (cells > MAX_CELLS) throw ToolError("Box too large (${box.describe()}: $cells blocks, max $MAX_CELLS): split it, or tighten y to the ground and the tallest build")
        val kinds = args.strings("kinds").ifEmpty { KINDS }.toSet()
        kinds.firstOrNull { it !in KINDS }?.let { throw ToolError("Unknown kind '$it' (${KINDS.joinToString(", ")})") }
        val limit = args.int("limit", 20).coerceIn(1, 500)
        val started = System.nanoTime()

        val frame = Frame(box, DefectGrid(box.sizeX + 2, box.sizeY, box.sizeZ + 2))
        val falls = read(world, frame)
        val furniture = furniture(world, frame)
        val result = Defects.search(frame.grid)
        val solid = frame.grid.cells.count { Defects.counts(it) }
        if (result.looseBlocks * 4 > solid) throw ToolError(
            "${result.looseBlocks} of the box's $solid blocks are held by nothing: its bottom (y=${box.min.y()}) must be at or under the ground",
        )
        val notes = ArrayList<String>()
        val pasted = pasted(plugin, world, frame)
        val findings = ArrayList<Finding>()
        if ("floating" in kinds || "floating_leaves" in kinds || "cut_trees" in kinds) findings += loose(frame, result, pasted)
        if ("floating" in kinds) {
            findings += unsupported(world, frame, result)
            findings += falling(falls)
        }
        val trees = trees(plugin, world, frame, result, pasted)
        findings += trees
        if ("cut_trees" in kinds) findings += missing(frame, pasted)
        if ("floating_displays" in kinds) {
            if (furniture == null) notes += "floating_displays: no furniture plugin on this server, skipped."
            else findings += displays(frame, furniture)
        }
        val wanted = findings.filter { it.kind in kinds }

        val fixed = if (args.bool("fix", false)) fix(world, wanted.filter { it.fixable }, frame) else null
        val byKind = kinds.associateWith { k -> wanted.filter { it.kind == k }.sortedByDescending { it.weight } }
        val shown = byKind.mapValues { it.value.take(limit) }
        val names = Sync.main { shown.values.flatten().associate { it.sample to Blocks.id(world.getBlockData(it.sample.x(), it.sample.y(), it.sample.z())) } }
        val seconds = (System.nanoTime() - started) / 1e9

        if (args.string("format", "text") == "json") return ToolResult.text(json(box, seconds, byKind, shown, names, fixed, notes).toString())
        val out = StringBuilder()
        out.appendLine("Defects in ${box.describe()}: ${frame.grid.size / 1_000_000} M blocks read in ${"%.1f".format(seconds)} s.")
        out.appendLine("Summary: " + byKind.entries.joinToString("; ") { (k, l) ->
            "$k ${l.size}" + if (l.isEmpty()) "" else " (${l.sumOf { it.count }} blocks" + l.count { it.fixable }.let { f -> if (f > 0) ", $f fixable" else "" } + ")"
        } + ".")
        notes.forEach { out.appendLine(it) }
        for ((kind, list) in shown) {
            if (list.isEmpty()) continue
            out.appendLine()
            out.appendLine("$kind (${byKind[kind]!!.size}${if (byKind[kind]!!.size > list.size) ", the ${list.size} biggest" else ""}):")
            list.forEachIndexed { n, f ->
                out.appendLine("${n + 1}. ${Box.fmt(f.at)}${f.box?.let { " (${it.sizeX}x${it.sizeY}x${it.sizeZ})" } ?: ""} ${f.reason(names[f.sample] ?: "?")}" + if (f.fixable) " [fixable]" else "")
            }
        }
        if (fixed != null) out.appendLine().appendLine(fixed.text)
        else if (wanted.any { it.fixable }) out.appendLine().appendLine("fix=true removes the ${wanted.count { it.fixable }} findings marked fixable (one undo step).")
        if (wanted.isEmpty()) out.appendLine("No defect found.")
        return ToolResult.text(out.toString())
    }

    /**
     * The findings of [kinds] in [box] as check issues, for `survey`: what find_defects lists, with a fix hint each.
     * Null when the box's bottom isn't at or under the ground (most blocks held by nothing).
     */
    fun issues(plugin: Foreman, world: World, box: Box, kinds: Set<String>): List<Checks.Issue>? {
        val frame = Frame(box, DefectGrid(box.sizeX + 2, box.sizeY, box.sizeZ + 2))
        val falls = read(world, frame)
        val furniture = furniture(world, frame)
        val result = Defects.search(frame.grid)
        if (result.looseBlocks * 4 > frame.grid.cells.count { Defects.counts(it) }) return null
        val pasted = pasted(plugin, world, frame)
        val findings = ArrayList<Finding>()
        if ("floating" in kinds || "floating_leaves" in kinds || "cut_trees" in kinds) findings += loose(frame, result, pasted)
        if ("floating" in kinds) {
            findings += unsupported(world, frame, result)
            findings += falling(falls)
        }
        findings += trees(plugin, world, frame, result, pasted)
        if ("cut_trees" in kinds) findings += missing(frame, pasted)
        if ("floating_displays" in kinds && furniture != null) findings += displays(frame, furniture)
        val wanted = findings.filter { it.kind in kinds }
        val names = Sync.main { wanted.associate { it.sample to Blocks.id(world.getBlockData(it.sample.x(), it.sample.y(), it.sample.z())) } }
        return wanted.map { f ->
            val (severity, hint) = when (f.kind) {
                "floating" -> (if (f.count >= 4) Checks.Severity.ERROR else Checks.Severity.WARNING) to
                    (if (f.fixable) "remove it (find_defects fix=true removes it safely)" else "hold it with a block under or beside it, or remove it")
                "floating_leaves" -> Checks.Severity.WARNING to "remove them (find_defects fix=true)"
                "cut_trees" -> Checks.Severity.ERROR to "remove the tree or rebuild its trunk down to the ground"
                "trees_in_builds" -> Checks.Severity.WARNING to "move the tree off the build or trim the logs and leaves touching it"
                else -> Checks.Severity.ERROR to "put it on the floor or give it a support"
            }
            Checks.Issue(f.kind, severity, f.at.x(), f.at.y(), f.at.z(), f.reason(names[f.sample] ?: "?"), hint, f.weight.toDouble())
        }
    }

    // ---- Reading ----------------------------------------------------------------------------------------------------

    /** Each block material's class ([Defects]), by ordinal; and whether it falls (sand, gravel…). */
    private val classes: Pair<ByteArray, BooleanArray> by lazy {
        Sync.main {
            val all = Material.entries
            val table = ByteArray(all.size)
            val falls = BooleanArray(all.size)
            all.forEach { m ->
                table[m.ordinal] = runCatching { classOf(m) }.getOrDefault(Defects.AIR)
                falls[m.ordinal] = runCatching { m.isBlock && m.hasGravity() }.getOrDefault(false)
            }
            table to falls
        }
    }

    private fun classOf(m: Material): Byte = when {
        !m.isBlock || m.isAir || m == Material.LIGHT || m == Material.STRUCTURE_VOID -> Defects.AIR
        m == Material.BARRIER -> Defects.INVISIBLE
        // Listed by name too: a server's datapacks may not tag the vanilla entries.
        Tag.LOGS.isTagged(m) || m.name.endsWith("_LOG") || m.name.endsWith("_WOOD") -> Defects.LOG_Y
        Tag.LEAVES.isTagged(m) || m.name.endsWith("_LEAVES") -> Defects.LEAVES
        Blocks.isLiquid(m) -> Defects.LIQUID
        Blocks.isNaturalGround(m) -> Defects.GROUND
        !m.isSolid -> Defects.PLANT
        else -> Defects.SOLID
    }

    /**
     * Reads the box and the ring around it into the grid, a row of chunks at a time (snapshots on the main thread, read
     * off it). Returns the blocks that fall (sand, gravel…) with air under them.
     */
    private fun read(world: World, frame: Frame): List<BlockVector3> {
        val (table, gravity) = classes
        val grid = frame.grid
        val y0 = frame.box.min.y()
        val falls = ArrayList<BlockVector3>()
        for (cz in (frame.oz shr 4)..((frame.oz + grid.nz - 1) shr 4)) {
            val row = Sync.main {
                ((frame.ox shr 4)..((frame.ox + grid.nx - 1) shr 4)).map { cx -> cx to world.getChunkAt(cx, cz).getChunkSnapshot(false, false, false, false) }
            }
            for ((cx, snapshot) in row) for (lx in 0..15) {
                val gx = (cx shl 4) + lx - frame.ox
                if (gx < 0 || gx >= grid.nx) continue
                for (lz in 0..15) {
                    val gz = (cz shl 4) + lz - frame.oz
                    if (gz < 0 || gz >= grid.nz) continue
                    var i = grid.index(gx, 0, gz)
                    var below = Defects.AIR
                    for (gy in 0 until grid.ny) {
                        val y = y0 + gy
                        val m = snapshot.getBlockType(lx, y, lz)
                        var c = table[m.ordinal]
                        if (c == Defects.LOG_Y && (snapshot.getBlockData(lx, y, lz) as? Orientable)?.axis.let { it != null && it != Axis.Y }) c = Defects.LOG
                        if (gravity[m.ordinal] && gy > 0 && below == Defects.AIR && !grid.ring(gx, gz)) falls += BlockVector3.at(frame.ox + gx, y, frame.oz + gz)
                        grid.cells[i++] = c
                        below = c
                    }
                }
            }
        }
        return falls
    }

    // ---- Pasted copies ------------------------------------------------------------------------------------------------

    /**
     * The copies pasted into the box that know their blocks, by chunk column, each told a tree or a build from what
     * its blocks are now: a tree's are mostly logs and leaves (or almost only logs: a dead tree), ground and plants aside.
     */
    private fun pasted(plugin: Foreman, world: World, frame: Frame): Map<Long, List<Pasted>> {
        val grid = frame.grid
        val out = HashMap<Long, MutableList<Pasted>>()
        for (i in plugin.worlds.instances(world.name)) {
            val written = i.written ?: continue
            if (i.box.intersect(frame.box) == null) continue
            val counts = IntArray(9)
            forWritten(i) { x, y, z -> frame.index(x, y, z).let { if (it >= 0) counts[grid.cells[it].toInt()]++ } }
            val logs = counts[Defects.LOG_Y.toInt()] + counts[Defects.LOG.toInt()]
            val leaves = counts[Defects.LEAVES.toInt()]
            val built = logs + leaves + counts[Defects.SOLID.toInt()]
            val tree = built > 0 && ((logs + leaves) >= 0.7 * built && leaves >= 0.2 * (logs + leaves) || logs >= 0.9 * built)
            val p = Pasted(i, tree)
            for (cx in (written.box.min.x() shr 4)..(written.box.max.x() shr 4)) for (cz in (written.box.min.z() shr 4)..(written.box.max.z() shr 4)) {
                out.getOrPut(column(cx, cz)) { ArrayList() } += p
            }
        }
        return out
    }

    private fun column(cx: Int, cz: Int) = (cx.toLong() shl 32) or (cz.toLong() and 0xffffffffL)

    /** The blocks [i]'s paste wrote. */
    private inline fun forWritten(i: Instance, block: (Int, Int, Int) -> Unit) {
        val w = i.written ?: return
        val b = w.box
        var bit = w.bits.nextSetBit(0)
        while (bit >= 0) {
            block(b.min.x() + bit % b.sizeX, b.min.y() + bit / b.sizeX / b.sizeZ, b.min.z() + bit / b.sizeX % b.sizeZ)
            bit = w.bits.nextSetBit(bit + 1)
        }
    }

    /** The copies whose paste wrote the block at [x], [y], [z]. */
    private fun writers(pasted: Map<Long, List<Pasted>>, x: Int, y: Int, z: Int): List<Pasted> =
        pasted[column(x shr 4, z shr 4)].orEmpty().filter { it.instance.written!!.has(x, y, z) }

    // ---- Floating -----------------------------------------------------------------------------------------------------

    private fun loose(frame: Frame, result: Defects.Result, pasted: Map<Long, List<Pasted>>): List<Finding> = result.loose.map { l ->
        val at = frame.at(l.first)
        val box = frame.box(l.min, l.max).takeIf { l.size > 1 }
        val logs = l.classes[Defects.LOG_Y.toInt()] + l.classes[Defects.LOG.toInt()]
        val leaves = l.classes[Defects.LEAVES.toInt()]
        val tree = if (logs > 0) writers(pasted, at.x(), at.y(), at.z()).firstOrNull { it.tree }?.instance else null
        when {
            l.kind == "cut_trees" || tree != null -> Finding(
                "cut_trees", at, l.size, { b -> "a tree (or part of one: $logs logs, $leaves leaves) floating: nothing under its trunk, e.g. $b" + (tree?.let { " (copy ${it.id} of ${it.asset})" } ?: "") },
                box = box, instance = tree?.id,
            )
            l.kind == "floating_leaves" -> Finding(
                "floating_leaves", at, l.size, { b -> "$leaves leaves held by no log nor block (a cut crown's remains), e.g. $b" + if (l.size > leaves) ", with ${l.size - leaves} plants" else "" },
                box = box, blocks = if (l.fixable) l.cells.map(frame::at) else emptyList(),
            )
            else -> Finding(
                "floating", at, l.size, { b -> if (l.size == 1) "$b in mid-air: nothing under or beside it" else "${l.size} blocks held by nothing (nothing under or beside them), e.g. $b" },
                box = box, blocks = if (l.fixable) l.cells.map(frame::at) else emptyList(),
            )
        }
    }

    /**
     * Plants and attached blocks (grass, flowers, torches) over air that can't stay where they are, grouped by 8x8 column:
     * the game drops them as soon as a block next to them changes. Those hanging under a block (vines under leaves) are
     * left out: decoration the game allows to stay. Fixing one takes the plants hanging under it too.
     */
    private fun unsupported(world: World, frame: Frame, result: Defects.Result): List<Finding> {
        val grid = frame.grid
        val cells = grid.cells
        val candidates = ArrayList<BlockVector3>()
        for (x in 1 until grid.nx - 1) for (z in 1 until grid.nz - 1) for (y in 1 until grid.ny) {
            val i = grid.index(x, y, z)
            if (cells[i] != Defects.PLANT || !result.held[i]) continue
            val below = cells[i - 1]
            val above = if (y + 1 < grid.ny) cells[i + 1] else Defects.AIR
            if (above != Defects.AIR && above != Defects.PLANT && above != Defects.LIQUID) continue
            if (below == Defects.AIR || below == Defects.LIQUID || below == Defects.PLANT) candidates += frame.at(i)
        }
        val loose = ArrayList<BlockVector3>()
        candidates.chunked(8192).forEach { batch ->
            loose += Sync.main { batch.filter { p -> world.getBlockAt(p.x(), p.y(), p.z()).let { !it.blockData.isSupported(it) } } }
        }
        fun hanging(p: BlockVector3): List<BlockVector3> {
            var i = frame.index(p.x(), p.y(), p.z())
            val out = arrayListOf(p)
            while (grid.y(i) > 0 && cells[i - 1] == Defects.PLANT) { i--; out += frame.at(i) }
            return out
        }
        return loose.groupBy { (it.x() shr 3).toLong() shl 32 or ((it.z() shr 3).toLong() and 0xffffffffL) }.values.map { l ->
            Finding(
                "floating", l.first(), l.size, { b ->
                    "${l.size} plant${if (l.size == 1) "" else "s"} or attached block${if (l.size == 1) "" else "s"} over air that can't stay there, e.g. $b" +
                        if (l.size > 1) " (" + l.drop(1).take(5).joinToString(" ") { Box.fmt(it) } + if (l.size > 6) " …)" else ")" else ""
                },
                blocks = l.flatMap(::hanging).distinct(),
            )
        }
    }

    /** Sand, gravel and other falling blocks over air, grouped by 8x8 column. */
    private fun falling(falls: List<BlockVector3>): List<Finding> =
        falls.groupBy { (it.x() shr 3).toLong() shl 32 or ((it.z() shr 3).toLong() and 0xffffffffL) }.values.map { l ->
            Finding("floating", l.first(), l.size, { b -> "${l.size} block${if (l.size == 1) "" else "s"} that fall when touched, over air, e.g. $b" })
        }

    // ---- Trees ------------------------------------------------------------------------------------------------------

    /** Trunks ending in the air (cut_trees) and trees touching builds or inside build claims (trees_in_builds). */
    private fun trees(plugin: Foreman, world: World, frame: Frame, result: Defects.Result, pasted: Map<Long, List<Pasted>>): List<Finding> {
        val grid = frame.grid
        val claims = plugin.worlds.reserved(world.name).filter { it.kind == "build" }.flatMap { c -> c.boxes.filter { it.intersect(frame.box) != null }.map { c.name to it } }
        val out = ArrayList<Finding>()
        for (t in result.trees) {
            if (!t.held) continue
            val owner = t.cells.asSequence().take(64).map { frame.at(it) }.mapNotNull { p -> writers(pasted, p.x(), p.y(), p.z()).firstOrNull { it.tree }?.instance }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val isTree = t.logs > 0 && (t.leaves > 0 || owner != null)
            val name = owner?.let { "${it.id} (${it.asset})" } ?: if (t.logs > 0) "a tree" else "leaves without a trunk"
            val base = frame.at(t.cells.filter { Defects.isLog(grid.cells[it]) }.minByOrNull { grid.y(it) } ?: t.cells.first())

            if (isTree && t.feet.isNotEmpty()) {
                val f = t.feet.maxBy { it.gap }
                val over = if (f.onto == Defects.LIQUID) "a liquid" else "air"
                out += Finding(
                    "cut_trees", frame.at(f.cell), t.feet.size, { b -> "$name: trunk ends over $over, ${f.gap} block${if (f.gap == 1) "" else "s"} above what is under it ($b)" + if (t.feet.size > 1) ", ${t.feet.size} such trunk ends" else "" },
                    instance = owner?.id, weight = f.gap,
                )
            }
            // A trunk is a tree; leaves alone are one only when they don't rest on anything (bushes, hedges and planters do).
            if (!isTree && (t.logs > 0 || t.onGround)) continue
            val touched = LinkedHashMap<String, Int>()
            var sample: Pair<BlockVector3, BlockVector3>? = null
            for (k in t.contacts.indices step 2) {
                val p = frame.at(t.contacts[k + 1])
                val writers = writers(pasted, p.x(), p.y(), p.z())
                if (writers.any { it.tree }) continue
                val build = writers.maxByOrNull { it.instance.id.length }?.instance
                if (owner != null && build != null && owner.id.startsWith("${build.id}/")) continue
                val label = build?.id ?: claims.firstOrNull { it.second.contains(p.x(), p.y(), p.z()) }?.let { "claim ${it.first}" } ?: "blocks not from a paste"
                touched.merge(label, 1, Int::plus)
                if (sample == null) sample = frame.at(t.contacts[k]) to p
            }
            val inside = LinkedHashMap<String, Int>()
            if (claims.isNotEmpty()) for (i in t.cells) {
                val p = frame.at(i)
                claims.firstOrNull { it.second.contains(p.x(), p.y(), p.z()) }?.let { inside.merge(it.first, 1, Int::plus) }
            }
            if (touched.isEmpty() && inside.isEmpty()) continue
            val contacts = touched.values.sum()
            val what = sample?.let { (c, _) -> if (Defects.isLog(grid.cells[frame.index(c.x(), c.y(), c.z())])) "a log" else "leaves" }
            out += Finding(
                "trees_in_builds", sample?.second ?: base, contacts + inside.values.sum(), { b ->
                    listOfNotNull(
                        if (touched.isEmpty()) null else "$name touches " + touched.entries.sortedByDescending { it.value }.take(3).joinToString(", ") { "${it.key} (${it.value})" } +
                            (if (touched.size > 3) " and ${touched.size - 3} more" else "") + ": $what at ${Box.fmt(sample!!.first)} against $b",
                        if (inside.isEmpty()) null else (if (touched.isEmpty()) "$name: " else "") + inside.entries.joinToString(", ") { "${it.value} blocks inside build claim ${it.key}" },
                    ).joinToString("; ")
                },
                sample = sample?.second ?: base, instance = owner?.id,
            )
        }
        return out
    }

    /**
     * Pasted trees missing blocks since their paste (air now where they put a block): cut by an edit or another paste.
     * A gap between two logs is a cut trunk or branch. Pastes that wrote air aren't read: what they wrote holds it.
     */
    private fun missing(frame: Frame, pasted: Map<Long, List<Pasted>>): List<Finding> {
        val grid = frame.grid
        val out = ArrayList<Finding>()
        for (p in pasted.values.flatten().distinctBy { it.instance.id }) {
            if (!p.tree || p.instance.air) continue
            var gone = 0
            var gaps = 0
            var total = 0
            var first: BlockVector3? = null
            forWritten(p.instance) { x, y, z ->
                val i = frame.index(x, y, z)
                if (i < 0) return@forWritten
                total++
                if (grid.cells[i] != Defects.AIR) return@forWritten
                gone++
                if (first == null) first = BlockVector3.at(x, y, z)
                if (logGap(frame, x, y, z)) gaps++
            }
            if (gone < 3 && gaps == 0) continue
            val at = first!!
            out += Finding(
                "cut_trees", at, gone, { _ -> "copy ${p.instance.id} of ${p.instance.asset}: $gone of its $total pasted blocks are air now" + (if (gaps > 0) ", $gaps of them between two logs (a cut trunk or branch)" else "") + ", e.g. ${Box.fmt(at)}" },
                box = p.instance.box, instance = p.instance.id, weight = gone + gaps * 20,
            )
        }
        return out
    }

    private fun logGap(frame: Frame, x: Int, y: Int, z: Int): Boolean {
        fun log(dx: Int, dy: Int, dz: Int) = frame.index(x + dx, y + dy, z + dz).let { it >= 0 && Defects.isLog(frame.grid.cells[it]) }
        return (log(0, 1, 0) && log(0, -1, 0)) || (log(1, 0, 0) && log(-1, 0, 0)) || (log(0, 0, 1) && log(0, 0, -1))
    }

    // ---- Furniture ----------------------------------------------------------------------------------------------------

    /**
     * The furniture in the box with its type's surfaces, null without a furniture plugin. Their collision cells (often
     * barriers) are made solid in the grid: blocks built against a furniture's model hang on it.
     */
    private fun furniture(world: World, frame: Frame): List<Pair<Furniture.Placed, Set<String>>>? {
        if (!Sync.main { Furniture.available }) return null
        Furniture.ensureLoaded(world, frame.box)
        val placed = Sync.main {
            Furniture.inBox(world, frame.box).distinctBy { it.handle ?: it.entity ?: "${it.id} ${it.x} ${it.y} ${it.z}" }
                .map { it to runCatching { Furniture.provider?.type(it.id)?.surfaces() }.getOrNull().orEmpty() }
        }
        for ((f, _) in placed) for (c in f.cells) {
            val i = frame.index(c.x(), c.y(), c.z())
            if (i >= 0 && frame.grid.cells[i] == Defects.INVISIBLE) frame.grid.cells[i] = Defects.SOLID
        }
        return placed
    }

    /** Floor furniture whose base has air under every block of it, no other furniture under it and no block beside it. */
    private fun displays(frame: Frame, placed: List<Pair<Furniture.Placed, Set<String>>>): List<Finding> {
        val grid = frame.grid
        fun cls(x: Int, y: Int, z: Int) = frame.index(x, y, z).let { if (it < 0) null else grid.cells[it] }
        val out = ArrayList<Finding>()
        for ((f, surfaces) in placed) {
            if (surfaces.isNotEmpty() && "floor" !in surfaces) continue
            val cells = f.cells.ifEmpty { listOf(BlockVector3.at(f.x, f.y, f.z)) }
            val own = cells.toSet()
            // Placed on a wall or under a ceiling, when it may be.
            if (surfaces.any { it != "floor" } && cells.any { c ->
                    listOf(intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1), intArrayOf(0, 1, 0)).any { d ->
                        val n = BlockVector3.at(c.x() + d[0], c.y() + d[1], c.z() + d[2])
                        n !in own && cls(n.x(), n.y(), n.z())?.let { it == Defects.SOLID || it == Defects.GROUND } == true
                    }
                }) continue
            val low = cells.minOf { it.y() }
            val base = cells.filter { it.y() == low }.map { it.x() to it.z() }.distinct()
            val under = base.map { (x, z) -> cls(x, low - 1, z) }
            if (under.any { it != Defects.AIR }) continue
            // Mounted against a block beside it (a plate on a post).
            if (base.any { (x, z) -> listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).any { (dx, dz) ->
                    BlockVector3.at(x + dx, low, z + dz) !in own && cls(x + dx, low, z + dz).let { it != null && it != Defects.AIR && it != Defects.PLANT && it != Defects.LEAVES }
                } }) continue
            var gap = 0
            while (base.all { (x, z) -> cls(x, low - 1 - gap, z) == Defects.AIR }) gap++
            // Standing on another furniture's model (a part of a vehicle, a lamp on a table without collision).
            if (placed.any { (o, _) ->
                    o !== f && o.y in low - gap - 1 until low && base.any { (x, z) -> kotlin.math.abs(o.x - x) <= 1 && kotlin.math.abs(o.z - z) <= 1 }
                }) continue
            out += Finding(
                "floating_displays", BlockVector3.at(f.x, f.y, f.z), base.size, { _ -> "furniture ${f.id}: nothing under its base (${base.size} block${if (base.size == 1) "" else "s"}), $gap block${if (gap == 1) "" else "s"} of air below" },
                weight = gap,
            )
        }
        return out
    }

    // ---- Fixing -------------------------------------------------------------------------------------------------------

    private class Fixed(val text: String, val removed: Map<String, Int>, val skipped: Int)

    /**
     * Removes the [fixable] findings' blocks (a double plant's other half with it), as one undo step: those still the
     * class they were read as and outside areas others locked. A log is a log either way up: the table says upright, the
     * grid read a sideways one as [Defects.LOG].
     */
    private fun fix(world: World, fixable: List<Finding>, frame: Frame): Fixed {
        val (table, _) = classes
        val targets = LinkedHashMap<BlockVector3, String>()
        fixable.forEach { f -> f.blocks.forEach { targets[it] = f.kind } }
        val removed = LinkedHashMap<String, Int>()
        var skipped = 0
        if (targets.isEmpty()) return Fixed("Nothing safe to fix.", removed, 0)
        val air = BukkitAdapter.adapt(Material.AIR.createBlockData())
        Edits.edit(world, "find_defects fix: ${targets.size} blocks") { session, _ ->
            for ((p, kind) in targets) {
                val data = world.getBlockData(p.x(), p.y(), p.z())
                val i = frame.index(p.x(), p.y(), p.z())
                if (i < 0 || !sameClass(table[data.material.ordinal], frame.grid.cells[i]) || Locks.locks(world.name, Box(p, p)) != null) { skipped++; continue }
                session.setBlock(p, air)
                removed.merge(kind, 1, Int::plus)
                if (data is Bisected) {
                    val other = p.add(0, if (data.half == Bisected.Half.BOTTOM) 1 else -1, 0)
                    if (world.getType(other.x(), other.y(), other.z()) == data.material) session.setBlock(other, air)
                }
            }
        }
        val text = "Fixed (one undo step): removed " + removed.entries.joinToString(", ") { "${it.value} ${it.key} blocks" } +
            if (skipped > 0) "; $skipped skipped (changed since, or in an area someone locked)" else ""
        return Fixed(text, removed, skipped)
    }

    private fun sameClass(now: Byte, read: Byte) = now == read || Defects.isLog(now) && Defects.isLog(read)

    // ---- JSON ---------------------------------------------------------------------------------------------------------

    private fun json(
        box: Box, seconds: Double, byKind: Map<String, List<Finding>>, shown: Map<String, List<Finding>>, names: Map<BlockVector3, String>, fixed: Fixed?,
        notes: List<String>,
    ) = JsonObject().apply {
        add("box", JsonArray().apply { listOf(box.min.x(), box.min.y(), box.min.z(), box.max.x(), box.max.y(), box.max.z()).forEach { add(it) } })
        addProperty("seconds", Math.round(seconds * 10) / 10.0)
        add("summary", JsonObject().apply {
            byKind.forEach { (k, l) ->
                add(k, JsonObject().apply { addProperty("findings", l.size); addProperty("blocks", l.sumOf { it.count }); addProperty("fixable", l.count { it.fixable }) })
            }
        })
        add("findings", JsonObject().apply {
            shown.forEach { (k, l) ->
                add(k, JsonArray().apply {
                    l.forEach { f ->
                        add(JsonObject().apply {
                            add("at", JsonArray().apply { add(f.at.x()); add(f.at.y()); add(f.at.z()) })
                            f.box?.let { b -> add("box", JsonArray().apply { listOf(b.min.x(), b.min.y(), b.min.z(), b.max.x(), b.max.y(), b.max.z()).forEach { add(it) } }) }
                            val block = names[f.sample] ?: "?"
                            addProperty("block", block)
                            addProperty("count", f.count)
                            addProperty("reason", f.reason(block))
                            addProperty("fixable", f.fixable)
                            f.instance?.let { addProperty("instance", it) }
                        })
                    }
                })
            }
        })
        fixed?.let { x -> add("fixed", JsonObject().apply { x.removed.forEach { (k, v) -> addProperty(k, v) }; addProperty("skipped", x.skipped) }) }
        add("notes", JsonArray().apply { notes.forEach { add(it) } })
    }
}
