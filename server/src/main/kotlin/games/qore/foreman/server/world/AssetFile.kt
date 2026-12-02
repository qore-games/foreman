package games.qore.foreman.server.world

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.mcp.ToolError
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * An asset file (`.fasset`): an asset area with everything in it, and the asset areas its nested copies copy, embedded by
 * their asset id so that the file stands alone. Gzipped NBT whose spec is the developers' page "Asset files"
 * (docs/developers/asset-files.md). Coordinates are the asset's own: blocks from the min corner of its bounds, exact
 * positions (entities, points) from the bottom centre of its [Content.origin] block. Lists are written in one order
 * whatever order the world holds things in, with no times nor UUIDs (entities are numbered), so the same asset always
 * gives the same bytes. Plain values, no world: [AssetFiles] reads one from a world and builds one into a world.
 */
class AssetFile(val asset: Content, val embedded: Map<String, Content>, val dataVersion: Int) {

    /**
     * One asset: its area's [name], [note], [tags] (without `asset`), [kind], [theme] and [data]; the [size] of its
     * bounds and its [origin] block (its area's anchor, else the bottom centre of the bounds: what a paste puts at its
     * position) from their min corner; where that corner was in [sourceWorld] when it
     * was written ([sourceMin], for plugins whose data names world positions); its [parts] and the [blocks] of its bounds,
     * `0` outside every part, else `n` for [palette]`[n - 1]`, x fastest then z then y.
     */
    class Content(
        val id: String, val name: String, val note: String, val tags: List<String>, val kind: String?, val theme: String, val data: JsonObject,
        val size: BlockVector3, val origin: BlockVector3, val sourceWorld: String, val sourceMin: BlockVector3,
        val parts: List<Box>, val palette: List<String>, val blocks: IntArray,
        val blockEntities: List<BlockEntity>, val blockData: List<BlockDataEntry>, val entities: List<Entity>, val furniture: List<Furniture>,
        val points: List<Owned<Point>>, val areas: List<Owned<Area>>, val copies: List<Copy>,
    ) {
        val bounds: Box get() = Box(BlockVector3.ZERO, size.subtract(1, 1, 1))

        fun index(x: Int, y: Int, z: Int) = (y * size.z() + z) * size.x() + x

        /** The blocks inside its parts that aren't air. */
        val solid: Int get() {
            val air = palette.indices.filter { palette[it] in AIR }.map { it + 1 }.toSet()
            return blocks.count { it != 0 && it !in air }
        }

        /** Its NBT compound without [sourceMin]: equal for two copies of one asset wherever they stand. */
        fun body(): ByteArray = Nbt.bytes(encode(this) - "Source")
    }

    /** A block entity's NBT (without its position) at [pos]. */
    class BlockEntity(val pos: BlockVector3, val nbt: Map<String, Any>)

    /** A block's entry of one namespace of plugins' block data ([ChunkBlockData]): its container's NBT. */
    class BlockDataEntry(val namespace: String, val pos: BlockVector3, val nbt: Map<String, Any>)

    /**
     * An entity, [x], [y], [z] from the bottom centre of the origin block, as SNBT without its UUID, position, rotation
     * and the server's bookkeeping; [copy]: the nested copy it belongs to (its local id), null for the asset's own.
     */
    class Entity(val x: Double, val y: Double, val z: Double, val yaw: Float, val pitch: Float, val snbt: String, val copy: String?)

    /** Furniture of the server's furniture plugin: its type, [root] block, yaw, state and its root display among the entities. */
    class Furniture(val type: String, val root: BlockVector3, val yaw: Float, val state: String, val entity: Int?)

    /**
     * A point or area and whose name it bears: [owner] null, its name as it is; [SELF], the asset's (its name is the
     * asset's name and the rest); else a nested copy's local id (its id in the world and the rest).
     */
    data class Owned<T>(val owner: String?, val value: T)

    /**
     * A copy of another asset nested in this one: its [id] here (`<asset name>-<n>`, under its parent's: `a-1/b-1`), the
     * [asset] it copies, its [origin] block, turn and mirror, its [box] and [parts], whether its paste wrote air and it
     * was [edited] since, which entities are its ([entities]: pairs of an entity's index in its asset, -1 when unknown,
     * and in this one) and the blocks it [written] (a bit per block of its box, x fastest then z then y).
     */
    class Copy(
        val id: String, val asset: String, val origin: BlockVector3, val rotate: Int, val mirror: Boolean, val air: Boolean, val edited: Boolean,
        val box: Box, val parts: List<Box>, val entities: List<Pair<Int, Int>>, val written: ByteArray?,
    ) {
        val parent: String? get() = id.substringBeforeLast('/', "").ifEmpty { null }
    }

    fun bytes(): ByteArray = Nbt.gzip(LinkedHashMap<String, Any>().apply {
        put("Version", VERSION)
        put("DataVersion", dataVersion)
        put("Asset", encode(asset))
        if (embedded.isNotEmpty()) put("Embedded", embedded.mapValues { encode(it.value) })
    })

    companion object {
        const val VERSION = 1
        const val EXTENSION = "fasset"
        const val SELF = "."
        private val AIR = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")

        /** The UUID standing for entity [index] of a file wherever entity UUIDs appear in its content. */
        fun uuid(index: Int) = UUID(0L, index + 1L)

        private val gson = GsonBuilder().disableHtmlEscaping().create()

        fun read(bytes: ByteArray): AssetFile {
            val root = runCatching { Nbt.read(bytes) }.getOrElse { throw ToolError("Not an asset file (${it.message})") }
            val version = root["Version"] as? Int ?: throw ToolError("Not an asset file: no Version")
            if (version > VERSION) throw ToolError("This asset file is of version $version, newer than this Foreman reads ($VERSION): update Foreman")
            @Suppress("UNCHECKED_CAST")
            val embedded = (root["Embedded"] as? Map<String, Any>).orEmpty().mapValues { (id, v) -> decode(v.map(id)) }
            return AssetFile(decode(root["Asset"].map("Asset")), embedded, root["DataVersion"] as? Int ?: 0)
        }

        private fun encode(c: Content): Map<String, Any> = LinkedHashMap<String, Any>().apply {
            put("Id", c.id)
            put("Name", c.name)
            if (c.note.isNotEmpty()) put("Note", c.note)
            if (c.tags.isNotEmpty()) put("Tags", c.tags)
            c.kind?.let { put("Kind", it) }
            if (c.theme.isNotEmpty()) put("Theme", c.theme)
            if (c.data.size() > 0) put("Data", json(c.data))
            put("Size", vec(c.size))
            put("Origin", vec(c.origin))
            put("Source", mapOf("World" to c.sourceWorld, "Min" to vec(c.sourceMin)))
            put("Parts", c.parts.map(::box))
            put("Palette", c.palette)
            put("Blocks", varints(c.blocks))
            if (c.blockEntities.isNotEmpty()) put("BlockEntities", c.blockEntities.map { mapOf("Pos" to vec(it.pos), "Nbt" to it.nbt) })
            if (c.blockData.isNotEmpty()) put("BlockData", c.blockData.map { mapOf("Namespace" to it.namespace, "Pos" to vec(it.pos), "Nbt" to it.nbt) })
            if (c.entities.isNotEmpty()) put("Entities", c.entities.map { e ->
                LinkedHashMap<String, Any>().apply {
                    put("Pos", listOf(e.x, e.y, e.z))
                    put("Rotation", listOf(e.yaw, e.pitch))
                    put("Snbt", e.snbt)
                    e.copy?.let { put("Copy", it) }
                }
            })
            if (c.furniture.isNotEmpty()) put("Furniture", c.furniture.map { f ->
                LinkedHashMap<String, Any>().apply {
                    put("Type", f.type)
                    put("Root", vec(f.root))
                    put("Yaw", f.yaw)
                    put("State", f.state)
                    f.entity?.let { put("Entity", it) }
                }
            })
            if (c.points.isNotEmpty()) put("Points", c.points.map { (owner, p) ->
                LinkedHashMap<String, Any>().apply {
                    put("Pos", listOf(p.x, p.y, p.z))
                    p.yaw?.let { put("Yaw", it) }
                    p.pitch?.let { put("Pitch", it) }
                    put("Type", p.type)
                    if (p.kind.isNotEmpty()) put("Kind", p.kind)
                    if (p.build.isNotEmpty()) put("Build", p.build)
                    if (p.room.isNotEmpty()) put("Room", p.room)
                    owner?.let { put("Owner", it) }
                    if (p.data.size() > 0) put("Data", json(p.data))
                }
            })
            if (c.areas.isNotEmpty()) put("Areas", c.areas.map { (owner, a) ->
                LinkedHashMap<String, Any>().apply {
                    put("Name", a.name)
                    owner?.let { put("Owner", it) }
                    put("Boxes", a.boxes.map(::box))
                    a.kind?.let { put("Kind", it) }
                    if (a.note.isNotEmpty()) put("Note", a.note)
                    if (a.theme.isNotEmpty()) put("Theme", a.theme)
                    if (a.tags.isNotEmpty()) put("Tags", a.tags)
                    if (a.data.size() > 0) put("Data", json(a.data))
                }
            })
            if (c.copies.isNotEmpty()) put("Copies", c.copies.map { s ->
                LinkedHashMap<String, Any>().apply {
                    put("Id", s.id)
                    put("Asset", s.asset)
                    put("Origin", vec(s.origin))
                    put("Rotate", s.rotate)
                    if (s.mirror) put("Mirror", 1.toByte())
                    if (s.air) put("Air", 1.toByte())
                    if (s.edited) put("Edited", 1.toByte())
                    put("Box", box(s.box))
                    put("Parts", s.parts.map(::box))
                    if (s.entities.isNotEmpty()) put("Entities", s.entities.flatMap { listOf(it.first, it.second) }.toIntArray())
                    s.written?.let { put("Written", it) }
                }
            })
        }

        private fun decode(m: Map<String, Any>): Content {
            val size = m.vec("Size")
            val blocks = unvarints(m["Blocks"] as? ByteArray ?: throw ToolError("Asset file: no Blocks"), size.x() * size.y() * size.z())
            return Content(
                m.str("Id"), m.str("Name"), m.str("Note", ""), m.strings("Tags"), m["Kind"] as? String, m.str("Theme", ""), m.json("Data"),
                size, m.vec("Origin"), m["Source"].map("Source").str("World"), m["Source"].map("Source").vec("Min"),
                m.list("Parts").map(::boxOf), m.strings("Palette"), blocks,
                m.list("BlockEntities").map { e -> e.map("BlockEntities").let { BlockEntity(it.vec("Pos"), it["Nbt"].map("Nbt")) } },
                m.list("BlockData").map { e -> e.map("BlockData").let { BlockDataEntry(it.str("Namespace"), it.vec("Pos"), it["Nbt"].map("Nbt")) } },
                m.list("Entities").map { e ->
                    val o = e.map("Entities")
                    val pos = o.list("Pos").map { (it as Number).toDouble() }
                    val rotation = o.list("Rotation").map { (it as Number).toFloat() }
                    Entity(pos[0], pos[1], pos[2], rotation.getOrElse(0) { 0f }, rotation.getOrElse(1) { 0f }, o.str("Snbt"), o["Copy"] as? String)
                },
                m.list("Furniture").map { e ->
                    val o = e.map("Furniture")
                    Furniture(o.str("Type"), o.vec("Root"), (o["Yaw"] as? Number)?.toFloat() ?: 0f, o.str("State", ""), o["Entity"] as? Int)
                },
                m.list("Points").map { e ->
                    val o = e.map("Points")
                    val pos = o.list("Pos").map { (it as Number).toDouble() }
                    Owned(o["Owner"] as? String, Point(
                        "", pos[0], pos[1], pos[2], o.str("Type"), o.str("Kind", ""), o.str("Build", ""), o.str("Room", ""),
                        (o["Yaw"] as? Number)?.toFloat(), (o["Pitch"] as? Number)?.toFloat(), o.json("Data"),
                    ))
                },
                m.list("Areas").map { e ->
                    val o = e.map("Areas")
                    Owned(o["Owner"] as? String, Area(o.str("Name"), "", o.list("Boxes").map(::boxOf), o["Kind"] as? String, o.str("Note", ""), o.str("Theme", ""), o.strings("Tags"), data = o.json("Data")))
                },
                m.list("Copies").map { e ->
                    val o = e.map("Copies")
                    val pairs = (o["Entities"] as? IntArray)?.toList()?.chunked(2)?.filter { it.size == 2 }?.map { it[0] to it[1] }.orEmpty()
                    Copy(
                        o.str("Id"), o.str("Asset"), o.vec("Origin"), o["Rotate"] as? Int ?: 0, o.flag("Mirror"), o.flag("Air"), o.flag("Edited"),
                        boxOf(o["Box"]!!), o.list("Parts").map(::boxOf), pairs, o["Written"] as? ByteArray,
                    )
                },
            )
        }

        /** [o] as JSON, its keys sorted at every depth. */
        fun json(o: JsonElement): String = gson.toJson(sorted(o))

        private fun sorted(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject().also { out -> e.keySet().sorted().forEach { out.add(it, sorted(e.get(it))) } }
            is JsonArray -> JsonArray().also { out -> e.forEach { out.add(sorted(it)) } }
            else -> e
        }

        private fun vec(v: BlockVector3) = intArrayOf(v.x(), v.y(), v.z())

        private fun box(b: Box) = intArrayOf(b.min.x(), b.min.y(), b.min.z(), b.max.x(), b.max.y(), b.max.z())

        private fun boxOf(v: Any): Box {
            val a = v as? IntArray ?: throw ToolError("Asset file: a box is not 6 ints")
            if (a.size != 6) throw ToolError("Asset file: a box is not 6 ints")
            return Box.of(BlockVector3.at(a[0], a[1], a[2]), BlockVector3.at(a[3], a[4], a[5]))
        }

        /** [values] as unsigned LEB128 varints, as Sponge schematics store their blocks. */
        private fun varints(values: IntArray): ByteArray {
            val out = ByteArrayOutputStream(values.size)
            for (v in values) {
                var n = v
                while (n and 0x7F.inv() != 0) {
                    out.write(n and 0x7F or 0x80)
                    n = n ushr 7
                }
                out.write(n)
            }
            return out.toByteArray()
        }

        private fun unvarints(bytes: ByteArray, count: Int): IntArray {
            val out = IntArray(count)
            var i = 0
            var at = 0
            while (i < count) {
                var value = 0
                var shift = 0
                while (true) {
                    if (at >= bytes.size) throw ToolError("Asset file: Blocks ends after $i of $count blocks")
                    val b = bytes[at++].toInt()
                    value = value or (b and 0x7F shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                out[i++] = value
            }
            return out
        }

        @Suppress("UNCHECKED_CAST")
        private fun Any?.map(what: String): Map<String, Any> = this as? Map<String, Any> ?: throw ToolError("Asset file: $what is not a compound")
        private fun Map<String, Any>.str(key: String): String = this[key] as? String ?: throw ToolError("Asset file: no $key")
        private fun Map<String, Any>.str(key: String, default: String): String = this[key] as? String ?: default
        private fun Map<String, Any>.list(key: String): List<Any> = (this[key] as? List<*>)?.filterNotNull().orEmpty()
        private fun Map<String, Any>.strings(key: String): List<String> = list(key).map { it as String }
        private fun Map<String, Any>.flag(key: String) = (this[key] as? Byte)?.toInt() == 1
        private fun Map<String, Any>.vec(key: String): BlockVector3 =
            (this[key] as? IntArray)?.takeIf { it.size == 3 }?.let { BlockVector3.at(it[0], it[1], it[2]) } ?: throw ToolError("Asset file: $key is not 3 ints")
        private fun Map<String, Any>.json(key: String): JsonObject = (this[key] as? String)?.let { JsonParser.parseString(it) as? JsonObject } ?: JsonObject()
    }
}
