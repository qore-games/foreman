package games.qore.foreman.server.world

import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard
import com.sk89q.worldedit.function.operation.Operations
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.regions.CuboidRegion
import com.sk89q.worldedit.session.ClipboardHolder
import com.sk89q.worldedit.util.concurrency.LazyReference
import com.sk89q.worldedit.world.block.BlockState
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.api.RegionCopyEvent
import games.qore.foreman.server.mcp.Caller
import games.qore.foreman.server.mcp.ToolError
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Entity
import org.enginehub.linbus.tree.LinByteArrayTag
import org.enginehub.linbus.tree.LinByteTag
import org.enginehub.linbus.tree.LinCompoundTag
import org.enginehub.linbus.tree.LinDoubleTag
import org.enginehub.linbus.tree.LinFloatTag
import org.enginehub.linbus.tree.LinIntArrayTag
import org.enginehub.linbus.tree.LinIntTag
import org.enginehub.linbus.tree.LinListTag
import org.enginehub.linbus.tree.LinLongArrayTag
import org.enginehub.linbus.tree.LinLongTag
import org.enginehub.linbus.tree.LinShortTag
import org.enginehub.linbus.tree.LinStringTag
import org.enginehub.linbus.tree.LinTag
import org.enginehub.linbus.tree.LinTagType
import java.util.BitSet
import java.util.UUID

/**
 * Asset files ([AssetFile]) read from a world and built into one. [export] reads an asset area as a paste would
 * ([AreaAssets.copy]: what lies in its parts) with the asset areas its nested copies copy; [import] builds a file's asset
 * in a world as an asset area of its own, its nested copies as copies of the assets it embeds (those this server lacks
 * imported beside it first); [copy] turns a file's content into what a paste reads.
 */
object AssetFiles {
    /** Blocks left between an import and the embedded assets imported beside it. */
    private const val GAP = 4
    /** Exact positions are kept to this fraction of a block: placed anywhere and read back, they give the same numbers. */
    private const val GRID = 1048576.0
    /** What an entity's NBT says of where and when it is rather than of what it is: left out of files. */
    private val VOLATILE = listOf(
        "UUID", "Pos", "Rotation", "Paper.Origin", "Paper.OriginWorld", "Paper.SpawnReason", "Spigot.ticksLived", "Bukkit.updateLevel",
        "WorldUUIDLeast", "WorldUUIDMost", "block_pos", "TileX", "TileY", "TileZ",
    )

    /** An asset area read into a file's content, with its entities' UUIDs in the content's order. */
    class Exported(val content: AssetFile.Content, val entities: List<UUID>)

    /** A file read from a world, its asset's entities in the file's order, and the assets of its nested copies it doesn't embed, with why. */
    class Export(val file: AssetFile, val entities: List<UUID>, val missing: Map<String, String>)

    // ---- Export ------------------------------------------------------------------------------------------------------

    /**
     * Reads [area] and the asset areas its nested copies copy (theirs too, each once) into a file, each at most [maxBlocks]
     * big. Off the main thread: it loads their chunks.
     */
    fun export(plugin: Foreman, area: Area, maxBlocks: Long): Export {
        val done = LinkedHashMap<String, Exported>()
        val missing = LinkedHashMap<String, String>()
        fun visit(a: Area, path: Set<String>): Exported {
            val id = AreaAssets.id(a)
            done[id]?.let { return it }
            a.bounds.requireVolume(maxBlocks, "export_asset ($id)")
            val copy = read(a)
            for (asset in copy.instances.map { it.asset }.distinct()) {
                if (asset in done || asset in missing) continue
                if (asset in path || asset == id) {
                    missing[asset] = "it holds a copy of itself"
                    continue
                }
                val inner = if (AreaAssets.isId(asset)) runCatching { AreaAssets.get(plugin.worlds, asset) }.getOrNull() else null
                if (inner == null) missing[asset] = if (AreaAssets.isId(asset)) "no such asset area in the loaded worlds" else "a schematic: the server it goes to needs it in its library"
                else visit(inner, path + id)
            }
            return content(a, copy) { done[it]?.entities }.also { done[id] = it }
        }
        val main = visit(area, emptySet())
        @Suppress("DEPRECATION")
        val file = AssetFile(main.content, done.filterKeys { it != main.content.id }.mapValues { it.value.content }, Bukkit.getUnsafe().dataVersion)
        return Export(file, main.entities, missing)
    }

    /** [area] as a paste reads it, its chunks and furniture loaded first. Off the main thread. */
    private fun read(area: Area): AreaAssets.Copy {
        val world = AreaAssets.world(area)
        val around = area.bounds.grow(Library.REACH, Library.REACH, Library.REACH)
        Furniture.ensureLoaded(world, around)
        Chunks.loadEntities(world, listOf(around))
        return Sync.main { AreaAssets.copy(area) }
    }

    /** [area] read into [copy] as a file's content, the entities of its nested copies' assets by [assetEntities]. */
    private fun content(area: Area, copy: AreaAssets.Copy, assetEntities: (String) -> List<UUID>?): Exported {
        val box = area.bounds
        val min = box.min
        val inner = copy.instances
        val nesting = AreaAssets.Nesting("", inner)
        val local = localIds(inner)
        fun owned(name: String): Pair<String?, String> {
            nesting.owner(name)?.let { return local.getValue(it.id) to name.removePrefix(it.id) }
            if (name == area.name || name.startsWith("${area.name}/")) return AssetFile.SELF to name.removePrefix(area.name)
            return null to name
        }
        fun rel(p: BlockVector3) = p.subtract(min)
        fun rel(b: Box) = Box(rel(b.min), rel(b.max))
        val ox = copy.origin.x() + 0.5
        val oy = copy.origin.y().toDouble()
        val oz = copy.origin.z() + 0.5

        // Entities in one order whatever the world's, numbered: their UUIDs in the content are their numbers'.
        val known = copy.entities.map { it.id }
        val zero = known.associateWith { UUID(0L, 0L) }
        val read = copy.entities.map { e -> snbt(e).let { Triple(e, it, Uuids.replace(it, zero)) } }
            .sortedWith(compareBy<Triple<AreaAssets.CopiedEntity, String, String>>({ q(it.first.location.y - oy) }, { q(it.first.location.z - oz) },
                { q(it.first.location.x - ox) }, { Placement.normalize(it.first.location.yaw) }, { it.first.location.pitch }, { it.third }))
        val order = read.map { it.first.id }
        val numbers = order.withIndex().associate { (i, id) -> id to AssetFile.uuid(i) }
        val entities = read.map { (e, snbt, _) ->
            val l = e.location
            AssetFile.Entity(q(l.x - ox), q(l.y - oy), q(l.z - oz), Placement.normalize(l.yaw), l.pitch, Uuids.replace(snbt, numbers), e.tag?.let(nesting::owner)?.let { local[it.id] })
        }
        val index = order.withIndex().associate { (i, id) -> id to i }

        val (palette, blocks, blockEntities) = blocks(copy, area, numbers)
        val blockData = copy.blockData.map { AssetFile.BlockDataEntry(it.namespace, rel(BlockVector3.at(it.x, it.y, it.z)), Uuids.replace(Nbt.read(it.data), numbers)) }
            .sortedWith(compareBy({ it.pos.y() }, { it.pos.z() }, { it.pos.x() }, { it.namespace }))
        val furniture = copy.furniture.map { AssetFile.Furniture(it.id, rel(BlockVector3.at(it.x, it.y, it.z)), it.yaw, it.state, it.entity?.let(index::get)) }
            .sortedWith(compareBy({ it.root.y() }, { it.root.z() }, { it.root.x() }, { it.type }, { it.entity }))
        val points = copy.points.map { p ->
            val (owner, build) = owned(p.build)
            AssetFile.Owned(owner, p.copy(world = "", x = q(p.x - ox), y = q(p.y - oy), z = q(p.z - oz), yaw = p.yaw?.let(Placement::normalize), build = build))
        }.sortedWith(compareBy({ it.owner ?: "" }, { it.value.build }, { it.value.type }, { it.value.kind }, { it.value.room }, { it.value.y }, { it.value.z }, { it.value.x }))
        val areas = copy.areas.map { a ->
            val (owner, name) = owned(a.name)
            AssetFile.Owned(owner, a.copy(name = name, world = "", boxes = a.boxes.map(::rel), lock = null))
        }.sortedWith(compareBy({ it.owner ?: "" }, { it.value.name }))
        val copies = inner.map { s ->
            val theirs = assetEntities(s.asset)
            val pairs = s.entities.mapNotNull { (asset, there) -> index[there]?.let { (theirs?.indexOf(asset) ?: -1) to it } }.sortedWith(compareBy({ it.second }, { it.first }))
            AssetFile.Copy(
                local.getValue(s.id), s.asset, rel(s.origin), s.rotate, s.mirror, s.air, s.id in copy.edited, rel(s.box), s.parts.map(::rel), pairs,
                s.written?.bits?.toByteArray(),
            )
        }.sortedBy { it.id }
        val content = AssetFile.Content(
            AreaAssets.id(area), area.name, area.note, area.tags - AreaAssets.TAG, area.kind, area.theme, area.data,
            BlockVector3.at(box.sizeX, box.sizeY, box.sizeZ), rel(copy.origin), area.world, min, area.boxes.map(::rel),
            palette, blocks, blockEntities, blockData, entities, furniture, points, areas, copies,
        )
        return Exported(content, order)
    }

    /** The palette, blocks and block entities of [copy] inside [area]'s parts, block entities naming its entities by their [numbers]. */
    private fun blocks(copy: AreaAssets.Copy, area: Area, numbers: Map<UUID, UUID>): Triple<List<String>, IntArray, List<AssetFile.BlockEntity>> {
        val box = area.bounds
        val parts = area.boxes
        val names = HashMap<BlockState, String>()
        val cells = arrayOfNulls<String>((box.volume).toInt())
        val blockEntities = ArrayList<AssetFile.BlockEntity>()
        var i = 0
        for (y in box.min.y()..box.max.y()) for (z in box.min.z()..box.max.z()) for (x in box.min.x()..box.max.x()) {
            val at = i++
            if (!parts.has(x, y, z)) continue
            val block = copy.clipboard.getFullBlock(BlockVector3.at(x, y, z))
            cells[at] = names.getOrPut(block.toImmutableState()) { BukkitAdapter.adapt(block.toImmutableState()).asString }
            val nbt = block.nbt ?: continue
            blockEntities += AssetFile.BlockEntity(BlockVector3.at(x, y, z).subtract(box.min), Uuids.replace(Lin.from(nbt) - "x" - "y" - "z", numbers))
        }
        val palette = cells.filterNotNull().distinct().sorted()
        val ids = palette.withIndex().associate { (n, s) -> s to n + 1 }
        return Triple(palette, IntArray(cells.size) { cells[it]?.let(ids::getValue) ?: 0 }, blockEntities)
    }

    /**
     * [e]'s NBT as SNBT, without what says where and when it is (its UUID, position and rotation, its riders' too, the
     * server's bookkeeping) nor the instance it was pasted by: what it is.
     */
    private fun snbt(e: AreaAssets.CopiedEntity): String {
        val nbt = EntityNbt.parse(e.snapshot.asString)
        VOLATILE.forEach(nbt::remove)
        val instance = "BukkitValues.\"${AreaAssets.INSTANCE_KEY}\""
        EntityNbt.remove(nbt, EntityNbt.path(instance))
        if (nbt["BukkitValues"] == "{}") nbt.remove("BukkitValues")
        var riders = "Passengers[]"
        repeat(3) {
            ((VOLATILE - "Rotation").map { "\"$it\"" } + instance).forEach { EntityNbt.remove(nbt, EntityNbt.path("$riders.$it")) }
            riders += ".Passengers[]"
        }
        return nbt.toString()
    }

    /** [v] on the [GRID]. */
    private fun q(v: Double) = Math.round(v * GRID) / GRID

    /**
     * The ids of [inner] in a file: `<asset name>-<n>`, n counting the copies of one asset under one parent by position,
     * under their parent's (`a-1/b-2`).
     */
    private fun localIds(inner: List<Instance>): Map<String, String> {
        val byId = inner.associateBy { it.id }
        val parents = inner.associate { s -> s.id to generateSequence(s.parent) { it.substringBeforeLast('/', "").ifEmpty { null } }.firstOrNull { it in byId } }
        val numbers = HashMap<String, Int>()
        inner.groupBy { parents[it.id] to base(it.asset) }.values.forEach { group ->
            group.sortedWith(compareBy({ it.origin.y() }, { it.origin.z() }, { it.origin.x() }, { it.rotate }, { it.mirror }, { it.id }))
                .forEachIndexed { n, s -> numbers[s.id] = n + 1 }
        }
        val out = HashMap<String, String>()
        fun local(s: Instance): String = out[s.id] ?: ((parents[s.id]?.let { local(byId.getValue(it)) + "/" } ?: "") + "${base(s.asset)}-${numbers[s.id]}").also { out[s.id] = it }
        inner.forEach { local(it) }
        return out
    }

    /** The name copies of [asset] are numbered after, as instance ids are. */
    private fun base(asset: String) = asset.substringAfterLast('/').lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').ifEmpty { "asset" }

    // ---- Reading for a paste -----------------------------------------------------------------------------------------

    /**
     * [content] as a paste reads an asset area ([AreaAssets.Copy]): standing where it was written
     * ([AssetFile.Content.sourceMin] in [AssetFile.Content.sourceWorld], loaded or not), named [name]. Its blocks in a
     * clipboard, its entities as snapshots numbered [AssetFile.uuid] (tagged with their nested copy's local id), its
     * furniture, block data, points and areas named as their owners say, and its nested copies under their local ids,
     * the entities of their assets by [assetEntities]. Main thread.
     */
    fun copy(content: AssetFile.Content, name: String = content.name, assetEntities: (String) -> List<UUID>? = { null }): AreaAssets.Copy {
        val min = content.sourceMin
        val world = content.sourceWorld
        val origin = min.add(content.origin)
        fun abs(p: BlockVector3) = p.add(min)
        fun abs(b: Box) = Box(abs(b.min), abs(b.max))
        fun named(owner: String?, rest: String) = when (owner) {
            null -> rest
            AssetFile.SELF -> name + rest
            else -> owner + rest
        }
        val ox = origin.x() + 0.5
        val oy = origin.y().toDouble()
        val oz = origin.z() + 0.5

        val bounds = abs(content.bounds)
        val clipboard = BlockArrayClipboard(CuboidRegion(bounds.min, bounds.max)).also { it.origin = origin }
        val states = states(content.palette)
        val tiles = content.blockEntities.associateBy { it.pos }
        var i = 0
        for (y in 0 until content.size.y()) for (z in 0 until content.size.z()) for (x in 0 until content.size.x()) {
            val v = content.blocks[i++]
            if (v == 0) continue
            val at = BlockVector3.at(x, y, z)
            val state = states[v - 1]
            val tile = tiles[at]
            val p = abs(at)
            if (tile == null) clipboard.setBlock(p, state)
            else clipboard.setBlock(p, state.toBaseBlock(LazyReference.computed(Lin.to(tile.nbt + mapOf("x" to p.x(), "y" to p.y(), "z" to p.z())) as LinCompoundTag)))
        }
        val factory = Bukkit.getEntityFactory()
        val entities = content.entities.mapIndexed { n, e ->
            val snapshot = runCatching { factory.createEntitySnapshot(e.snbt) }.getOrElse { throw ToolError("Entity $n of ${content.id} can't be read here: ${it.message}") }
            AreaAssets.CopiedEntity(AssetFile.uuid(n), Location(null, ox + e.x, oy + e.y, oz + e.z, e.yaw, e.pitch), snapshot, e.copy)
        }
        val furniture = content.furniture.map { f -> abs(f.root).let { Furniture.Placed(f.type, it.x(), it.y(), it.z(), f.yaw, f.state, entity = f.entity?.let(AssetFile::uuid)) } }
        val blockData = content.blockData.map { abs(it.pos).let { p -> ChunkBlockData.Entry(it.namespace, p.x(), p.y(), p.z(), Nbt.bytes(it.nbt)) } }
        val points = content.points.map { (owner, p) -> owner to p.copy(world = world, x = ox + p.x, y = oy + p.y, z = oz + p.z, build = named(owner, p.build)) }
        val areas = content.areas.map { (owner, a) -> owner to a.copy(name = named(owner, a.name), world = world, boxes = a.boxes.map(::abs)) }
        val instances = content.copies.map { s ->
            val theirs = assetEntities(s.asset)
            val (sourceWorld, sourceArea) = source(s.asset)
            val box = abs(s.box)
            Instance(
                s.id, world, s.asset, sourceWorld, sourceArea, abs(s.origin), s.rotate, box,
                points.filter { it.first == s.id }.map { it.second }, areas.filter { it.first == s.id }.map { it.second.name },
                s.entities.associate { (asset, here) -> (theirs?.getOrNull(asset) ?: AssetFile.uuid(here)) to AssetFile.uuid(here) }, 0L, "",
                s.written?.let { Written(box, BitSet.valueOf(it)) }, mirror = s.mirror, parts = s.parts.map(::abs), air = s.air,
            )
        }
        val area = Area(name, world, content.parts.map(::abs), content.kind, content.note, content.theme, (content.tags + AreaAssets.TAG).distinct(), data = content.data)
            .let { a -> if (origin == AreaAssets.origin(a.bounds)) a else a.copy(anchor = origin) }
        return AreaAssets.Copy(
            area, origin, clipboard, entities, furniture, blockData, points.map { it.second }, areas.map { it.second }, instances,
            content.copies.filter { it.edited }.map { it.id }.toSet(),
        )
    }

    /** The world and area of asset [id] (null for a schematic): the loaded asset area's, else read from the id. */
    private fun source(id: String): Pair<String?, String?> {
        if (!AreaAssets.isId(id)) return null to null
        runCatching { AreaAssets.get(Foreman.instance.worlds, id) }.getOrNull()?.let { return it.world to it.name }
        val rest = id.removePrefix(AreaAssets.PREFIX)
        return rest.substringBefore('/') to rest.substringAfter('/')
    }

    /** [palette]'s block states on this server; those it doesn't know are an error that names them. */
    private fun states(palette: List<String>): List<BlockState> {
        val unknown = ArrayList<String>()
        val states = palette.map { s ->
            runCatching { BukkitAdapter.adapt(Bukkit.createBlockData(s)) }.getOrElse {
                unknown += s
                BukkitAdapter.adapt(Material.AIR.createBlockData())
            }
        }
        if (unknown.isNotEmpty()) throw ToolError("This server doesn't know ${unknown.size} block state${if (unknown.size > 1) "s" else ""} of the file: ${unknown.take(5).joinToString(", ")}")
        return states
    }

    // ---- Import ------------------------------------------------------------------------------------------------------

    /** An asset a file's copies copy, as this server has it: its [id] here and its entities' UUIDs in its content's order. */
    class Resolved(val id: String, val entities: List<UUID>?)

    /** What became of an asset a file's copies copy: [how] it was found, linked or imported. */
    class Fate(val asset: String, val how: String)

    /** An asset built into a world: its area, the box it occupies, its nested copies and what came with it. */
    class Built(
        val area: Area, val box: Box, val instances: List<Instance>, val entities: Int, val furniture: Int, val replaced: Int, val lost: Int,
        val kept: Int, val blockData: Int, val points: Int, val areas: List<String>, val renamed: List<String>,
    )

    /** What [import] did: the asset built, those built beside it, and what became of every asset its copies copy. */
    class Imported(val main: Built, val beside: List<Built>, val fates: List<Fate>, val blocks: Int)

    /**
     * Builds [file] in [world] (off the main thread), its origin at [position], as the asset area [name] (taking
     * the name of an area there when [replace]): its blocks (air included, inside its parts), block data, entities,
     * furniture, points and areas, and its nested copies as copies of the assets it embeds. An embedded asset whose id
     * this server has is linked to it (its content compared); one it lacks is imported first beside the main one, in a
     * row east of it, each where nothing stands nor someone else's lock. Refused where something stands (blocks,
     * entities, asset areas, claims, copies) unless [allowOverlap] (the caller checks claims and locks). One undo step.
     */
    fun import(plugin: Foreman, file: AssetFile, world: World, position: BlockVector3, name: String, replace: Boolean, allowOverlap: Boolean): Imported {
        val worlds = plugin.worlds
        val main = file.asset
        val existing = worlds.area(name, world.name)
        if (existing != null && !replace) throw ToolError("An area named $name is already in ${world.name} (${existing.describe()}): pass replace: true to take its name, or give another name")
        val min = position.subtract(main.origin)
        val footprint = Box(min, min.add(main.size).subtract(1, 1, 1)).requireVolume(plugin.limits.maxEditBlocks.toLong(), "import_asset")
        val parts = parts(main, position)
        Chunks.loadEntities(world, listOf(footprint))
        if (!allowOverlap) Sync.main { occupied(world, parts, except = existing?.name) }?.let {
            throw ToolError("Something stands where it would go (${footprint.describe()}): $it. Pick an empty spot, or pass allow_overlap: true to build over it")
        }

        // The assets its copies copy, those it embeds and this server lacks imported first (theirs before them).
        val resolved = HashMap<String, Resolved>()
        val fates = ArrayList<Fate>()
        val toImport = ArrayList<AssetFile.Content>()
        fun resolve(id: String, path: Set<String>) {
            if (id in resolved || toImport.any { it.id == id } || id in path) return
            val embedded = file.embedded[id]
            val here = if (AreaAssets.isId(id)) runCatching { AreaAssets.get(worlds, id) }.getOrNull() else null
            when {
                here != null -> {
                    val ours = export(plugin, here, Long.MAX_VALUE)
                    val differs = embedded != null && !ours.file.asset.body().contentEquals(embedded.body())
                    resolved[id] = Resolved(id, ours.entities)
                    fates += Fate(id, "linked to this server's" + if (differs) " (its content differs from the file's)" else if (embedded == null) "" else " (same content)")
                }
                embedded != null -> {
                    embedded.copies.map { it.asset }.distinct().forEach { resolve(it, path + id) }
                    toImport += embedded
                }
                !AreaAssets.isId(id) && (id == Clipboards.ASSET || runCatching { plugin.assets.get(id) }.isSuccess) -> {
                    resolved[id] = Resolved(id, null)
                    fates += Fate(id, "linked to this server's schematic")
                }
                else -> {
                    resolved[id] = Resolved(id, null)
                    fates += Fate(id, "missing: neither in the file nor on this server (its copies name it, syncs will fail)")
                }
            }
        }
        main.copies.map { it.asset }.distinct().forEach { resolve(it, emptySet()) }
        val volume = footprint.volume + toImport.sumOf { it.bounds.volume }
        if (volume > plugin.limits.maxEditBlocks) throw ToolError(
            "import_asset is limited to ${plugin.limits.maxEditBlocks} blocks (limits.max-edit-blocks): with the ${toImport.size} assets it embeds that " +
                "this server lacks, built beside it, it would build $volume",
        )

        // Where those go: east of it, in a row, each where nothing stands.
        val spots = ArrayList<Triple<AssetFile.Content, BlockVector3, String>>()
        var x = footprint.max.x() + GAP + 1
        val taken = HashSet<String>()
        for (c in toImport) {
            var spot: BlockVector3? = null
            repeat(32) {
                if (spot != null) return@repeat
                val at = BlockVector3.at(x, footprint.min.y(), footprint.min.z())
                val box = Box(at, at.add(c.size).subtract(1, 1, 1))
                Chunks.loadEntities(world, listOf(box))
                val free = runCatching { Locks.guard(world.name, box) }.isSuccess && Sync.main { occupied(world, listOf(box)) } == null
                if (free) spot = at else x += c.size.x() + GAP
            }
            val at = spot ?: throw ToolError("No free spot east of ${footprint.describe()} for ${c.id} (${c.size.x()}x${c.size.y()}x${c.size.z()}): free some room there")
            val free = freeName(worlds, world.name, c.name, taken)
            taken += free
            spots += Triple(c, at.add(c.origin), free)
            x = at.x() + c.size.x() + GAP
        }
        Chunks.loadEntities(world, (listOf(footprint) + spots.map { (c, p, _) -> Box(p.subtract(c.origin), p.subtract(c.origin).add(c.size).subtract(1, 1, 1)) })
            .map { it.grow(Library.REACH, Library.REACH, Library.REACH) })

        val label = "import ${main.id} as $name at ${Box.fmt(position)}"
        val (built, change) = Edits.scoped(world, label) { scope ->
            val beside = spots.map { (c, at, free) ->
                build(scope, c, at, free, null, resolved).also { (b, entities) ->
                    val id = AreaAssets.id(b.area)
                    resolved[c.id] = Resolved(id, entities)
                    fates += Fate(c.id, "imported as $id at ${b.box.describe()}" + if (id != c.id) " (no ${c.id} on this server)" else "")
                }.first
            }
            build(scope, main, position, name, existing, resolved).first to beside
        }
        return Imported(built.first, built.second, fates, change.blocks)
    }

    /** [name], or `<name>_<n>` with the lowest n free, in [world] and not in [taken]. */
    private fun freeName(worlds: WorldData, world: String, name: String, taken: Set<String>): String =
        generateSequence(1) { it + 1 }.map { if (it == 1) name else "${name}_$it" }.first { worlds.area(it, world) == null && it !in taken }

    /**
     * What stands in [boxes]: blocks, entities, asset areas and claims (but [except]) and copies there, in words; null
     * when nothing does. Main thread.
     */
    fun occupied(world: World, boxes: List<Box>, except: String? = null): String? {
        val worlds = Foreman.instance.worlds
        var blocks = 0
        for (box in boxes) {
            val snapshots = Snapshots(world, box.min.x(), box.min.z(), box.max.x(), box.max.z()).load()
            for (x in box.min.x()..box.max.x()) for (y in box.min.y()..box.max.y()) for (z in box.min.z()..box.max.z()) if (!snapshots.type(x, y, z).isAir) blocks++
        }
        val entities = boxes.flatMap { Library.entities(world, it) }.distinct().size
        fun meets(others: List<Box>) = others.any { o -> boxes.any { it.intersect(o) != null } }
        val areas = worlds.areas(world.name).filter { it.name != except && (it.reserved || AreaAssets.TAG in it.tags) && meets(it.boxes) }.map { it.name }
        val copies = worlds.instances(world.name).filter { meets(it.parts) }.map { it.id }
        val found = listOfNotNull(
            blocks.takeIf { it > 0 }?.let { "$it blocks" }, entities.takeIf { it > 0 }?.let { "$it entities" },
            areas.takeIf { it.isNotEmpty() }?.let { "areas ${it.take(4).joinToString(", ")}" }, copies.takeIf { it.isNotEmpty() }?.let { "copies ${it.take(4).joinToString(", ")}" },
        )
        return if (found.isEmpty()) null else found.joinToString(", ")
    }

    /** The boxes [content]'s parts take with its origin at [position]. */
    fun parts(content: AssetFile.Content, position: BlockVector3): List<Box> {
        val min = position.subtract(content.origin)
        return content.parts.map { Box(it.min.add(min), it.max.add(min)) }
    }

    /**
     * Builds [content] into the scope's world as the asset area [name], its origin at [position], in place of [replaced]
     * (an area of that name): blocks, block data, entities (furniture through its provider), the event telling plugins,
     * then its area, points, areas and nested copies (copies of [resolved] assets), all removed on undo. Returns it with its
     * entities' UUIDs in its content's order. Main thread.
     */
    private fun build(scope: EditScope, content: AssetFile.Content, position: BlockVector3, name: String, replaced: Area?, resolved: Map<String, Resolved>): Pair<Built, List<UUID>> {
        val world = scope.world
        val worlds = Foreman.instance.worlds
        val copy = copy(content, name) { resolved[it]?.entities }
        val placement = Placement(copy.origin, 0, position)
        val result = placement.box(copy.area.bounds)
        Chunks.keepLoaded(world, result.grow(Library.REACH, Library.REACH, Library.REACH))
        scope.change.touch(result)

        val paste = ClipboardHolder(copy.clipboard).createPaste(scope.session).to(position).ignoreAirBlocks(false).copyEntities(false).copyBiomes(false)
        AreaAssets.mask(copy.parts, emptyList())?.let { paste.maskSource(it) }
        Operations.complete(paste.build())
        scope.flush()
        val blockData = ChunkBlockData.copy(copy.blockData, placement, world, scope.change)

        // The ids of its nested copies here: top ones the world's next free ones, the others under their parent's.
        val ids = HashMap<String, String>()
        val used = worlds.instances(world.name).flatMap { i -> i.id.split('/').runningReduce { a, b -> "$a/$b" } }.toHashSet()
        for (s in content.copies.sortedBy { it.id.count { c -> c == '/' } }) {
            val parent = s.parent
            ids[s.id] = if (parent != null) ids.getValue(parent) + "/" + s.id.substringAfterLast('/')
            else s.id.substringBeforeLast('-').let { b -> generateSequence(1) { it + 1 }.map { "$b-$it" }.first { it !in used } }.also { used += it }
        }

        val provider = Furniture.provider
        val roots = if (provider != null) copy.furniture.mapNotNull { it.entity }.toSet() else emptySet()
        val pasted = LinkedHashMap<UUID, UUID>()
        val spawnedRoots = HashMap<UUID, Entity>()
        var entities = 0
        for (e in copy.entities) {
            val at = placement.location(e.location, world)
            val entity = e.snapshot.createEntity(at)
            entity.setRotation(at.yaw, at.pitch)
            e.tag?.let(ids::get)?.let { id -> (listOf(entity) + passengers(entity)).forEach { AreaAssets.tag(it, id) } }
            pasted[e.id] = entity.uniqueId
            if (e.id in roots) spawnedRoots[e.id] = entity
            else {
                entities++
                (listOf(entity) + passengers(entity)).forEach { scope.change.spawnedEntities += it.uniqueId to it.location }
            }
        }
        val source = Bukkit.getWorld(copy.area.world) ?: world
        Bukkit.getPluginManager().callEvent(placement.event(RegionCopyEvent.Kind.PASTE, source, copy.area.bounds, world, pasted, clipboard = true, parts = copy.parts, imported = true))

        var taken = 0
        var again = 0
        var lost = 0
        if (provider != null) {
            val adopted = Furniture.inBox(world, result).filter { it.handle != null }.associateBy { it.entity }
            for (f in copy.furniture) {
                val entity = f.entity?.let(spawnedRoots::get)
                val placed = entity?.let { adopted[it.uniqueId] }
                if (placed != null) {
                    scope.change.spawnedFurniture += placed.handle!!
                    taken++
                    continue
                }
                // A provider that doesn't take in copied furniture places it again.
                entity?.remove()
                f.entity?.let { pasted.remove(it) }
                val placedAgain = provider.type(f.id)?.let { Furniture.spawn(world, it, placement.block(f.x, f.y, f.z), placement.yaw(f.yaw), f.state, scope.change) }
                if (placedAgain == null) lost++
                else {
                    again++
                    val tag = f.entity?.let { root -> copy.entities.firstOrNull { it.id == root }?.tag?.let(ids::get) }
                    placedAgain.entity?.let { e -> tag?.let { t -> world.getEntity(e)?.let { AreaAssets.tag(it, t) } }; f.entity?.let { pasted[it] = e } }
                }
            }
        }
        val kept = if (provider == null) content.furniture.size else 0
        val own = content.entities.indices.map { pasted[AssetFile.uuid(it)] ?: UUID(0L, 0L) }

        // Its records: the asset area, its points and areas (named after it or its copies), its nested copies.
        fun named(owner: String?, rest: String) = when (owner) {
            null -> rest
            AssetFile.SELF -> name + rest
            else -> ids.getValue(owner) + rest
        }
        val renamed = ArrayList<String>()
        val areaNames = HashSet<String>()
        val areas = content.areas.map { (owner, a) ->
            val wanted = named(owner, a.name)
            val free = if (worlds.area(wanted, world.name) == null && wanted !in areaNames && wanted != name) wanted
                else freeName(worlds, world.name, wanted, areaNames + name).also { renamed += "$wanted → $it" }
            areaNames += free
            owner to placement.area(a.copy(name = free, world = world.name, boxes = a.boxes.map { Box(it.min.add(content.sourceMin), it.max.add(content.sourceMin)) }), world.name)
        }
        val points = content.points.map { (owner, p) ->
            owner to placement.point(p.copy(world = world.name, x = copy.origin.x() + 0.5 + p.x, y = copy.origin.y() + p.y, z = copy.origin.z() + 0.5 + p.z, build = named(owner, p.build)), world.name)
        }
        val area = Area(name, world.name, copy.parts.map(placement::box), content.kind, content.note, content.theme, copy.area.tags, data = content.data, anchor = copy.area.anchor?.let(placement::block))
        val now = System.currentTimeMillis()
        val by = Caller.current()?.name ?: Caller.CONSOLE.name
        val records = copy.instances.map { s ->
            val c = content.copies.first { it.id == s.id }
            val target = resolved[c.asset]
            val asset = target?.id ?: c.asset
            val (sourceWorld, sourceArea) = source(asset)
            val box = placement.box(s.box)
            Instance(
                ids.getValue(s.id), world.name, asset, sourceWorld, sourceArea, placement.block(s.origin), s.rotate, box,
                points.filter { it.first == s.id }.map { it.second }, areas.filter { it.first == s.id }.map { it.second.name },
                c.entities.mapNotNull { (theirs, here) -> pasted[AssetFile.uuid(here)]?.let { (target?.entities?.getOrNull(theirs) ?: it) to it } }.toMap(), now, by,
                s.written?.let { Written(box, it.bits) }, mirror = s.mirror, parts = s.parts.map(placement::box), air = s.air,
            )
        }
        worlds.put(area)
        areas.forEach { worlds.put(it.second) }
        if (points.isNotEmpty()) worlds.addPoints(world.name, points.map { it.second })
        worlds.putInstances(records)
        val edited = copy.edited.mapNotNull(ids::get).toSet()
        val fingerprinted = Fingerprints.taken(world, records, edited)
        worlds.putInstances(fingerprinted)
        scope.change.restores += Runnable {
            if (Bukkit.getWorld(world.name) == null) return@Runnable
            fingerprinted.asReversed().forEach(AreaAssets::forget)
            areas.forEach { worlds.remove(it.second.name, world.name) }
            val placedPoints = points.map { it.second }
            if (placedPoints.isNotEmpty()) worlds.removePoints(world.name) { it in placedPoints }
            worlds.remove(name, world.name)
            replaced?.let(worlds::put)
        }
        return Built(area, result, fingerprinted, entities, taken, again, lost, kept, blockData, points.size, areas.map { it.second.name }, renamed) to own
    }

    private fun passengers(e: Entity): List<Entity> = e.passengers.flatMap { listOf(it) + passengers(it) }

    // ---- NBT ---------------------------------------------------------------------------------------------------------

    /** WorldEdit's NBT (block entities) as [Nbt] values and back. */
    private object Lin {
        fun from(tag: LinCompoundTag): Map<String, Any> = tag.value().mapValues { (_, v) -> value(v) }

        private fun value(t: LinTag<*>): Any = when (t) {
            is LinCompoundTag -> from(t)
            is LinListTag<*> -> t.value().map { value(it) }
            else -> t.value()!!
        }

        @Suppress("UNCHECKED_CAST")
        fun to(v: Any): LinTag<*> = when (v) {
            is Byte -> LinByteTag.of(v)
            is Short -> LinShortTag.of(v)
            is Int -> LinIntTag.of(v)
            is Long -> LinLongTag.of(v)
            is Float -> LinFloatTag.of(v)
            is Double -> LinDoubleTag.of(v)
            is ByteArray -> LinByteArrayTag.of(*v)
            is String -> LinStringTag.of(v)
            is IntArray -> LinIntArrayTag.of(*v)
            is LongArray -> LinLongArrayTag.of(*v)
            is Map<*, *> -> LinCompoundTag.of(v.entries.associate { (k, e) -> k as String to to(e!!) })
            is List<*> -> {
                val items = v.map { to(it!!) }
                val type = (items.firstOrNull()?.type() ?: LinTagType.endTag()) as LinTagType<LinTag<*>>
                LinListTag.of(type, items as List<LinTag<*>>)
            }
            else -> throw IllegalArgumentException("Not an NBT value: ${v.javaClass.name}")
        }
    }

    /** Entity UUIDs in NBT and SNBT, as int arrays (`[I;a,b,c,d]`) and as text, put in place of others. */
    private object Uuids {
        private val INTS = Regex("""\[I;\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*]""")
        private val TEXT = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")

        fun replace(snbt: String, map: Map<UUID, UUID>): String {
            if (map.isEmpty()) return snbt
            val ints = INTS.replace(snbt) { m ->
                val a = IntArray(4) { m.groupValues[it + 1].toLong().toInt() }
                map[of(a)]?.let { u -> ints(u).joinToString(",", "[I;", "]") } ?: m.value
            }
            return text(ints, map)
        }

        @Suppress("UNCHECKED_CAST")
        fun replace(nbt: Map<String, Any>, map: Map<UUID, UUID>): Map<String, Any> = if (map.isEmpty()) nbt else value(nbt, map) as Map<String, Any>

        private fun value(v: Any, map: Map<UUID, UUID>): Any = when (v) {
            is Map<*, *> -> v.entries.associate { (k, e) -> k as String to value(e!!, map) }
            is List<*> -> v.map { value(it!!, map) }
            is IntArray -> if (v.size == 4) map[of(v)]?.let(::ints) ?: v else v
            is String -> text(v, map)
            else -> v
        }

        private fun text(s: String, map: Map<UUID, UUID>) =
            TEXT.replace(s) { m -> runCatching { UUID.fromString(m.value) }.getOrNull()?.let(map::get)?.toString() ?: m.value }

        private fun of(a: IntArray) = UUID((a[0].toLong() shl 32) or (a[1].toLong() and 0xFFFFFFFFL), (a[2].toLong() shl 32) or (a[3].toLong() and 0xFFFFFFFFL))

        private fun ints(u: UUID) = intArrayOf((u.mostSignificantBits shr 32).toInt(), u.mostSignificantBits.toInt(), (u.leastSignificantBits shr 32).toInt(), u.leastSignificantBits.toInt())
    }
}
