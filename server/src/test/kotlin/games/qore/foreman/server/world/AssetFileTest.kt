package games.qore.foreman.server.world

import com.google.gson.JsonObject
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.mcp.ToolError
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.GZIPOutputStream

/** Asset files read back, and crafted ones refused before anything is built from them. */
class AssetFileTest {
    private fun v(x: Int, y: Int, z: Int) = BlockVector3.at(x, y, z)

    private val limits = AssetFile.Limits(1 shl 20, 4 shl 20, 1_000_000)

    /** A 3x2x3 asset of stone: an entity, a point, an area and a nested copy of `area:w/lamp` holding the entity. */
    private fun asset(id: String = "area:w/hut") = AssetFile.Content(
        id, id.substringAfterLast('/'), "a hut", listOf("small"), "build", "", JsonObject(),
        v(3, 2, 3), v(1, 0, 1), "w", v(100, 64, 100), listOf(Box(v(0, 0, 0), v(2, 1, 2))), listOf("minecraft:stone"), IntArray(18) { 1 },
        emptyList(), emptyList(),
        listOf(AssetFile.Entity(0.0, 1.0, 0.0, 90f, 0f, mapOf("id" to "minecraft:marker"), "lamp-1")),
        emptyList(),
        listOf(AssetFile.Owned(AssetFile.SELF, Point("", 0.0, 1.0, 0.0, "container", "chest", "", "kitchen"))),
        listOf(AssetFile.Owned(AssetFile.SELF, Area("/kitchen", "", listOf(Box(v(0, 0, 0), v(1, 1, 1)))))),
        listOf(AssetFile.Copy("lamp-1", "area:w/lamp", v(1, 1, 1), 90, false, false, false, Box(v(1, 1, 1), v(1, 1, 1)), emptyList(), listOf(0 to 0), null)),
    )

    private fun file(vararg embedded: AssetFile.Content) = AssetFile(asset(), embedded.associateBy { it.id }, 4000)

    /** [file]'s bytes with its NBT changed by [change] (its root, then its `Asset`). */
    @Suppress("UNCHECKED_CAST")
    private fun crafted(file: AssetFile = file(), change: (MutableMap<String, Any>, MutableMap<String, Any>) -> Unit): ByteArray {
        val root = Nbt.read(file.bytes()) as MutableMap<String, Any>
        change(root, root["Asset"] as MutableMap<String, Any>)
        return Nbt.gzip(root)
    }

    private fun refused(bytes: ByteArray, says: String) {
        val e = assertThrows(ToolError::class.java) { AssetFile.read(bytes, limits) }
        assertTrue(says in e.message!!, e.message)
    }

    private fun gzip(raw: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(raw) } }.toByteArray()

    /** Raw NBT: a root compound holding one tag of [type] named `x` whose payload starts with [payload]. */
    private fun raw(type: Int, payload: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).use {
            it.writeByte(10); it.writeUTF("")
            it.writeByte(type); it.writeUTF("x")
            it.payload()
        }
    }.toByteArray()

    @Test
    fun aFileReadsBackAsItWasWritten() {
        val bytes = file(asset("area:w/lamp")).bytes()
        val read = AssetFile.read(bytes, limits)
        assertEquals("area:w/hut", read.asset.id)
        assertArrayEquals(asset().blocks, read.asset.blocks)
        assertEquals(listOf("area:w/lamp"), read.embedded.keys.toList())
        assertEquals(1, read.asset.entities.size)
        assertArrayEquals(bytes, read.bytes(), "the same asset, the same bytes")
    }

    @Test
    fun entityDataIsNbtOfAnySize() {
        // Far more than the 64 KB an NBT string holds: an item frame's book, a display's long text.
        val pages = List(2000) { "page $it ".repeat(12) }
        val book = AssetFile.Entity(0.0, 0.0, 0.0, 0f, 0f, mapOf("id" to "minecraft:item_frame", "Item" to mapOf("pages" to pages)), null)
        val big = AssetFile(asset().let { a ->
            AssetFile.Content(a.id, a.name, a.note, a.tags, a.kind, a.theme, a.data, a.size, a.origin, a.sourceWorld, a.sourceMin, a.parts, a.palette,
                a.blocks, a.blockEntities, a.blockData, a.entities + book, a.furniture, a.points, a.areas, a.copies)
        }, emptyMap(), 4000)
        @Suppress("UNCHECKED_CAST")
        val read = AssetFile.read(big.bytes(), limits).asset.entities[1].nbt!!["Item"] as Map<String, Any>
        assertEquals(pages, read["pages"])

        // A tool may write it as SNBT instead.
        val snbt = AssetFile.read(crafted { _, a -> a.first("Entities").apply { remove("Nbt"); put("Snbt", "{id:\"minecraft:marker\"}") } }, limits)
        assertEquals("{id:\"minecraft:marker\"}", snbt.asset.entities[0].snbt)
        refused(crafted { _, a -> a.first("Entities").remove("Nbt") }, "neither Nbt nor Snbt")
    }

    @Test
    fun filesOverTheLimitsAreRefused() {
        val bytes = file().bytes()
        val small = assertThrows(ToolError::class.java) { AssetFile.read(bytes, AssetFile.Limits(bytes.size - 1L, 1 shl 20, 1000)) }
        assertTrue("max-asset-file-mb" in small.message!!)
        // Small gzipped, big unpacked.
        val bomb = gzip(raw(7) { writeInt(8 shl 20); write(ByteArray(8 shl 20)) })
        assertTrue(bomb.size < 64 * 1024)
        refused(bomb, "max-asset-data-mb")
        // A writer refuses what a reader would.
        val e = assertThrows(ToolError::class.java) { file().bytes(AssetFile.Limits(Long.MAX_VALUE, 64, Long.MAX_VALUE)) }
        assertTrue("max-asset-data-mb" in e.message!!)
    }

    @Test
    fun lengthsAreCheckedAgainstTheBytesLeft() {
        // An int array of 2^28 ints in a few bytes, a list of ten million compounds: refused before allocating.
        refused(gzip(raw(11) { writeInt(1 shl 28) }), "a length of")
        refused(gzip(raw(9) { writeByte(10); writeInt(10_000_000) }), "a length of")
        refused(gzip(raw(9) { writeByte(0); writeInt(5) }), "a list of 5")
        refused(raw(12) { writeInt(-1) }, "a length of")
        // Many values in few bytes: empty compounds, one byte each.
        val many = gzip(raw(9) { writeByte(10); writeInt(200_000); write(ByteArray(200_000)); writeByte(0) })
        val e = assertThrows(ToolError::class.java) { AssetFile.read(many, AssetFile.Limits(1 shl 20, 1 shl 20, 1000)) }
        assertTrue("more values" in e.message!!, e.message)
    }

    @Test
    fun sizesAndBlocksAreChecked() {
        refused(crafted { _, a -> a["Size"] = intArrayOf(0, 2, 3) }, "size of")
        refused(crafted { _, a -> a["Size"] = intArrayOf(2000, 2000, 2000) }, "max-edit-blocks")
        refused(crafted { _, a -> a["Size"] = intArrayOf(65536, 65536, 1) }, "max-edit-blocks")
        refused(crafted { _, a -> a["Blocks"] = ByteArray(18) { 2 } }, "palette of 1")
        refused(crafted { _, a -> a["Blocks"] = ByteArray(17) { 1 } }, "Blocks")
        refused(crafted { _, a -> a["Blocks"] = ByteArray(19) { 1 } }, "past its 18 blocks")
        refused(crafted { _, a -> a["Blocks"] = ByteArray(18) { -1 } }, "not a varint")
        refused(crafted { _, a -> a["Parts"] = listOf(intArrayOf(0, 0, 0, 3, 1, 2)) }, "a part")
        refused(crafted { _, a -> a["Origin"] = intArrayOf(Int.MAX_VALUE, 0, 0) }, "origin")
    }

    @Suppress("UNCHECKED_CAST")
    private fun MutableMap<String, Any>.first(key: String) = (this[key] as List<Any>)[0] as MutableMap<String, Any>

    @Test
    fun whatItHoldsStaysNearItsBounds() {
        refused(crafted { _, a -> a.first("Entities")["Pos"] = listOf(1000.0, 0.0, 0.0) }, "entity 0")
        refused(crafted { _, a -> a.first("Entities")["Pos"] = listOf(Double.NaN, 0.0, 0.0) }, "entity 0")
        refused(crafted { _, a -> a.first("Points")["Pos"] = listOf(0.0, -40.0, 0.0) }, "point container")
        refused(crafted { _, a -> a.first("Areas")["Boxes"] = listOf(intArrayOf(0, 0, 0, 400, 1, 1)) }, "area /kitchen")
        refused(crafted { _, a -> a.first("Copies")["Box"] = intArrayOf(-100, 0, 0, 1, 1, 1) }, "nested copy lamp-1")
        refused(crafted { _, a -> a["BlockEntities"] = listOf(mapOf("Pos" to intArrayOf(3, 0, 0), "Nbt" to mapOf("id" to "chest"))) }, "block entity")
    }

    @Test
    fun whatItNamesItHas() {
        refused(crafted { _, a -> a.first("Entities")["Copy"] = "lamp-2" }, "no nested copy")
        refused(crafted { _, a -> a.first("Points")["Owner"] = "stove-1" }, "no nested copy")
        refused(crafted { _, a -> a.first("Copies")["Entities"] = intArrayOf(0, 5) }, "names entity 5")
        refused(crafted { _, a -> a.first("Copies")["Id"] = "lamp-1/bulb-1"; a.first("Entities")["Copy"] = "lamp-1/bulb-1" }, "which it doesn't have")
        refused(crafted { _, a -> a.first("Copies")["Rotate"] = 45 }, "turned 45")
        refused(crafted { _, a -> a.first("Copies")["Asset"] = "../../etc" }, "no asset")
        refused(crafted { _, a -> a["Furniture"] = listOf(mapOf("Type" to "chair", "Root" to intArrayOf(0, 0, 0), "Yaw" to 0f, "State" to "", "Entity" to 3)) }, "names entity 3")
        refused(crafted(file(asset("area:w/lamp"))) { root, _ ->
            @Suppress("UNCHECKED_CAST") val embedded = root["Embedded"] as MutableMap<String, Any>
            embedded["area:w/other"] = embedded.remove("area:w/lamp")!!
        }, "says it is area:w/lamp")
    }

    @Test
    fun namesAreAsWorldsHaveThem() {
        refused(crafted { _, a -> a["Name"] = "two words" }, "not a name")
        refused(crafted { _, a -> a["Id"] = "hut" }, "area:<world>/<area>")
        refused(crafted { _, a -> a["Tags"] = listOf("Not A Tag") }, "not a tag")
        refused(crafted { _, a -> a.first("Areas")["Name"] = "kitchen\nroom" }, "not a name")
        refused(crafted { _, a -> a["Palette"] = listOf("minecraft:stone stone") }, "palette entry")
        refused(crafted { _, a -> a.first("Entities")["Pos"] = "here" }, "unreadable")
    }
}
