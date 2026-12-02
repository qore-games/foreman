package games.qore.foreman.server.world

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.mcp.ToolError
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * An asset file (`.fasset`): an asset area with everything in it, and the asset areas its nested copies copy, embedded by
 * their asset id so that the file stands alone. Gzipped NBT whose spec is the developers' page "Asset files"
 * (docs/developers/asset-files.md). Coordinates are the asset's own: blocks from the min corner of its bounds, exact
 * positions (entities, points) from the bottom centre of its [Content.origin] block. Lists are written in one order
 * whatever order the world holds things in, with no times nor UUIDs (entities are numbered), so the same asset always
 * gives the same bytes. Plain values, no world: [AssetFiles] reads one from a world and builds one into a world. Files are
 * read within [Limits], and what they hold is checked before anything is built from it.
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
     * An entity, [x], [y], [z] from the bottom centre of the origin block: its [nbt] without its UUID, position, rotation
     * and the server's bookkeeping (or, in a file another tool wrote, [snbt]: the same as SNBT); [copy]: the nested copy
     * it belongs to (its local id), null for the asset's own.
     */
    class Entity(
        val x: Double, val y: Double, val z: Double, val yaw: Float, val pitch: Float, val nbt: Map<String, Any>?, val copy: String?, val snbt: String? = null,
    )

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

    /**
     * What a file may weigh: [fileBytes] gzipped, [dataBytes] of NBT once unpacked, and [blocks] in the bounds of each
     * asset it holds (config.yml `limits`).
     */
    class Limits(val fileBytes: Long, val dataBytes: Long, val blocks: Long) {
        companion object {
            val NONE = Limits(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        }
    }

    /** The file's bytes; refused over [limits] (a file too big to be read back). */
    fun bytes(limits: Limits = Limits.NONE): ByteArray {
        val root = LinkedHashMap<String, Any>().apply {
            put("Version", VERSION)
            put("DataVersion", dataVersion)
            put("Asset", encode(asset))
            if (embedded.isNotEmpty()) put("Embedded", embedded.mapValues { encode(it.value) })
        }
        val data = Nbt.bytes(root).size.toLong()
        if (data > limits.dataBytes) throw ToolError("It would hold ${mb(data)} of NBT once unpacked, more than limits.max-asset-data-mb (${mb(limits.dataBytes)}): split the asset")
        return Nbt.gzip(root).also {
            if (it.size > limits.fileBytes) throw ToolError("It would weigh ${mb(it.size.toLong())}, more than limits.max-asset-file-mb (${mb(limits.fileBytes)}): split the asset")
        }
    }

    companion object {
        const val VERSION = 1
        const val EXTENSION = "fasset"
        const val SELF = "."
        private val AIR = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")

        /** The UUID standing for entity [index] of a file wherever entity UUIDs appear in its content. */
        fun uuid(index: Int) = UUID(0L, index + 1L)

        private val gson = GsonBuilder().disableHtmlEscaping().create()

        /** The file [file], refused over [limits] before it is read. */
        fun read(file: File, limits: Limits): AssetFile {
            val size = file.length()
            if (size > limits.fileBytes) throw ToolError("${file.name} weighs ${mb(size)}, more than limits.max-asset-file-mb (${mb(limits.fileBytes)})")
            return read(file.readBytes(), limits)
        }

        /**
         * A file's bytes, read within [limits] and checked: what it holds stays near its assets' bounds, names what it
         * has (palette entries, entities, nested copies) and is named as worlds name things. Anything else is a [ToolError].
         */
        fun read(bytes: ByteArray, limits: Limits = Limits.NONE): AssetFile {
            if (bytes.size > limits.fileBytes) throw ToolError("The file weighs ${mb(bytes.size.toLong())}, more than limits.max-asset-file-mb (${mb(limits.fileBytes)})")
            val root = try {
                Nbt.read(bytes, limits.dataBytes)
            } catch (e: Exception) {
                throw ToolError("Not an asset file (${e.message})" + if (limits.dataBytes != Long.MAX_VALUE) " (limits.max-asset-data-mb: ${mb(limits.dataBytes)})" else "")
            }
            val version = root["Version"] as? Int ?: throw ToolError("Not an asset file: no Version")
            if (version > VERSION) throw ToolError("This asset file is of version $version, newer than this Foreman reads ($VERSION): update Foreman")
            return try {
                @Suppress("UNCHECKED_CAST")
                val embedded = (root["Embedded"] as? Map<String, Any>).orEmpty().mapValues { (id, v) ->
                    decode(v.map(id), limits).also { if (it.id != id || !ID.matches(id)) throw ToolError("Asset file: the embedded asset $id says it is ${it.id}") }
                }
                AssetFile(decode(root["Asset"].map("Asset"), limits), embedded, root["DataVersion"] as? Int ?: 0)
            } catch (e: ToolError) {
                throw e
            } catch (e: Exception) {
                throw ToolError("Asset file: unreadable (${e.javaClass.simpleName}: ${e.message})")
            }
        }

        private fun mb(bytes: Long) = if (bytes < 1048576) "%.1f KB".format(bytes / 1024.0) else "%.1f MB".format(bytes / 1048576.0)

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
                    if (e.nbt != null) put("Nbt", e.nbt) else put("Snbt", e.snbt!!)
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

        private fun decode(m: Map<String, Any>, limits: Limits): Content {
            val id = m.str("Id")
            val size = m.vec("Size")
            if (size.x() <= 0 || size.y() <= 0 || size.z() <= 0) throw ToolError("Asset file: $id has a size of ${Box.fmt(size)}")
            val volume = size.x().toLong() * size.y() * size.z()
            if (volume > limits.blocks) throw ToolError("Asset file: $id is ${size.x()}x${size.y()}x${size.z()}, $volume blocks, more than limits.max-edit-blocks (${limits.blocks})")
            val palette = m.strings("Palette")
            val blocks = unvarints(m["Blocks"] as? ByteArray ?: throw ToolError("Asset file: no Blocks"), volume.toInt(), palette.size)
            return Content(
                id, m.str("Name"), m.str("Note", ""), m.strings("Tags"), m["Kind"] as? String, m.str("Theme", ""), m.json("Data"),
                size, m.vec("Origin"), m["Source"].map("Source").str("World"), m["Source"].map("Source").vec("Min"),
                m.list("Parts").map(::boxOf), palette, blocks,
                m.list("BlockEntities").map { e -> e.map("BlockEntities").let { BlockEntity(it.vec("Pos"), it["Nbt"].map("Nbt")) } },
                m.list("BlockData").map { e -> e.map("BlockData").let { BlockDataEntry(it.str("Namespace"), it.vec("Pos"), it["Nbt"].map("Nbt")) } },
                m.list("Entities").map { e ->
                    val o = e.map("Entities")
                    val pos = o.list("Pos").map { (it as Number).toDouble() }
                    val rotation = o.list("Rotation").map { (it as Number).toFloat() }
                    val nbt = o["Nbt"]?.map("an entity's Nbt")
                    Entity(
                        pos[0], pos[1], pos[2], rotation.getOrElse(0) { 0f }, rotation.getOrElse(1) { 0f }, nbt, o["Copy"] as? String,
                        if (nbt == null) o["Snbt"] as? String ?: throw ToolError("Asset file: an entity has neither Nbt nor Snbt") else null,
                    )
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
                        boxOf(o["Box"] ?: throw ToolError("Asset file: a copy has no Box")), o.list("Parts").map(::boxOf), pairs, o["Written"] as? ByteArray,
                    )
                },
            ).also(::check)
        }

        /** Room left around an asset's bounds for what may stand or show outside its blocks: entities, points, areas, copies. */
        private const val MARGIN = Library.REACH
        /** An asset id: `area:<world>/<area>`. */
        private val ID = Regex("""area:[^\s\p{Cntrl}/]+/[^\s\p{Cntrl}]+""")
        /** An area's name, or the rest of one after its owner's (empty, or `/kitchen`). */
        private val NAME = Regex("""[^\s\p{Cntrl}]{0,256}""")
        /** A nested copy's id in a file: `<asset name>-<n>`, under its parent's. */
        private val COPY = Regex("""[a-z0-9_-]+-[1-9][0-9]{0,8}(/[a-z0-9_-]+-[1-9][0-9]{0,8}){0,31}""")
        /** A schematic of the library, or a clipboard. */
        private val SCHEMATIC = Regex("""[a-z0-9_]+(/[a-z0-9_]+)*""")
        /** Free text that stays on one line: a block state, a point's type, a furniture type. */
        private val WORD = Regex("""[^\s\p{Cntrl}]{1,1024}""")

        /**
         * Refuses [c] unless what it holds is where an asset of its size may hold it and names what it has: blocks of its
         * palette (checked as they are read), block entities and block data in its bounds, entities, furniture, points,
         * areas and nested copies near them ([MARGIN]), furniture and copies naming entities it has, owners and parents
         * among its copies, names as worlds have them.
         */
        private fun check(c: Content) {
            fun fail(what: String): Nothing = throw ToolError("Asset file: ${c.id}: $what")
            val bounds = c.bounds
            val near = bounds.grow(MARGIN, MARGIN, MARGIN)
            fun near(x: Double, y: Double, z: Double, what: String) {
                // Exact positions are from the bottom centre of the origin block.
                val ax = c.origin.x() + 0.5 + x
                val ay = c.origin.y() + y
                val az = c.origin.z() + 0.5 + z
                if (!(ax >= near.min.x() && ax <= near.max.x() + 1.0 && ay >= near.min.y() && ay <= near.max.y() + 1.0 && az >= near.min.z() && az <= near.max.z() + 1.0)) {
                    fail("$what at [$x, $y, $z] from its origin stands outside it")
                }
            }
            fun inside(b: Box, room: Box, what: String) {
                if (!room.containsBox(b)) fail("$what ${b.describe()} lies outside it (${room.describe()})")
            }
            fun name(n: String, what: String, empty: Boolean = false) {
                if (!NAME.matches(n) || (!empty && n.isEmpty())) fail("$what '${n.take(80)}' is not a name")
            }

            if (!ID.matches(c.id)) fail("its id is not area:<world>/<area>")
            name(c.name, "its name")
            c.tags.forEach { if (!Area.isTag(it)) fail("tag '${it.take(80)}' is not a tag") }
            c.kind?.let { name(it, "its kind") }
            if (c.parts.isEmpty()) fail("it has no parts")
            c.parts.forEach { inside(it, bounds, "a part") }
            val far = maxOf(c.size.x(), c.size.y(), c.size.z()) + MARGIN
            if (!bounds.grow(far, far, far).contains(c.origin.x(), c.origin.y(), c.origin.z())) fail("its origin ${Box.fmt(c.origin)} is far from it")
            c.palette.forEach { if (!WORD.matches(it)) fail("palette entry '${it.take(80)}' is not a block state") }
            c.blockEntities.forEach { if (!bounds.contains(it.pos.x(), it.pos.y(), it.pos.z())) fail("a block entity at ${Box.fmt(it.pos)} lies outside it") }
            c.blockData.forEach {
                if (!bounds.contains(it.pos.x(), it.pos.y(), it.pos.z())) fail("block data at ${Box.fmt(it.pos)} lies outside it")
                if (!WORD.matches(it.namespace)) fail("block data namespace '${it.namespace.take(80)}' is not a name")
            }

            val copies = c.copies.map { it.id }
            if (copies.size != copies.toSet().size) fail("two nested copies have one id")
            fun owner(o: String?, what: String) {
                if (o != null && o != SELF && o !in copies) fail("$what belongs to ${o.take(80)}, no nested copy of it")
            }
            c.entities.forEachIndexed { n, e ->
                if (!(e.yaw.isFinite() && e.pitch.isFinite())) fail("entity $n has no rotation")
                near(e.x, e.y, e.z, "entity $n")
                e.copy?.let { if (it !in copies) fail("entity $n belongs to ${it.take(80)}, no nested copy of it") }
            }
            c.furniture.forEach { f ->
                if (!WORD.matches(f.type)) fail("furniture type '${f.type.take(80)}' is not a name")
                if (!near.contains(f.root.x(), f.root.y(), f.root.z())) fail("furniture ${f.type} at ${Box.fmt(f.root)} lies outside it")
                f.entity?.let { if (it !in c.entities.indices) fail("furniture ${f.type} names entity $it of ${c.entities.size}") }
            }
            c.points.forEach { (o, p) ->
                owner(o, "a point")
                near(p.x, p.y, p.z, "point ${p.type}")
                if (p.yaw?.isFinite() == false || p.pitch?.isFinite() == false) fail("point ${p.type} has no rotation")
                if (!WORD.matches(p.type)) fail("a point's type '${p.type.take(80)}' is not a name")
                name(p.kind, "point ${p.type}'s kind", empty = true)
                name(p.build, "point ${p.type}'s build", empty = true)
                name(p.room, "point ${p.type}'s room", empty = true)
            }
            c.areas.forEach { (o, a) ->
                owner(o, "area ${a.name}")
                name(a.name, "an area", empty = o != null)
                if (a.boxes.isEmpty()) fail("area ${a.name} has no boxes")
                a.boxes.forEach { inside(it, near, "area ${a.name}") }
                a.tags.forEach { if (!Area.isTag(it)) fail("area ${a.name}'s tag '${it.take(80)}' is not a tag") }
            }
            c.copies.forEach { s ->
                s.parent?.let { if (it !in copies) fail("nested copy ${s.id} is under ${it}, which it doesn't have") }
                if (!COPY.matches(s.id)) fail("nested copy '${s.id.take(80)}' has no copy id")
                if (!(ID.matches(s.asset) || SCHEMATIC.matches(s.asset))) fail("nested copy ${s.id} copies '${s.asset.take(80)}', no asset")
                if (s.rotate !in setOf(0, 90, 180, 270)) fail("nested copy ${s.id} is turned ${s.rotate}°")
                inside(s.box, near, "nested copy ${s.id}")
                s.parts.forEach { inside(it, near, "a part of nested copy ${s.id}") }
                if (!near.contains(s.origin.x(), s.origin.y(), s.origin.z())) fail("nested copy ${s.id}'s origin ${Box.fmt(s.origin)} lies outside it")
                s.written?.let { if (it.size.toLong() > (s.box.volume + 7) / 8) fail("nested copy ${s.id} wrote more blocks than its box has") }
                s.entities.forEach { (theirs, here) ->
                    if (theirs < -1 || here !in c.entities.indices) fail("nested copy ${s.id} names entity $here of ${c.entities.size}")
                }
            }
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

        /** [count] varints of [bytes], each at most [max] (a palette's size): fewer, more or greater ones are an error. */
        private fun unvarints(bytes: ByteArray, count: Int, max: Int): IntArray {
            if (bytes.size < count) throw ToolError("Asset file: Blocks holds ${bytes.size} bytes for $count blocks")
            val out = IntArray(count)
            var i = 0
            var at = 0
            while (i < count) {
                var value = 0
                var shift = 0
                while (true) {
                    if (at >= bytes.size) throw ToolError("Asset file: Blocks ends after $i of $count blocks")
                    if (shift > 28) throw ToolError("Asset file: block $i is not a varint")
                    val b = bytes[at++].toInt()
                    value = value or (b and 0x7F shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                if (value < 0 || value > max) throw ToolError("Asset file: block $i is entry $value of a palette of $max")
                out[i++] = value
            }
            if (at != bytes.size) throw ToolError("Asset file: Blocks has ${bytes.size - at} bytes past its $count blocks")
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
