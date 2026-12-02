package games.qore.foreman.server.world

import games.qore.foreman.server.mcp.ToolError
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutput
import java.io.DataOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Named Binary Tag, Minecraft's binary format, read and written without the server's classes: Foreman's asset files
 * ([AssetFile]) and the block data they carry. Tags are plain values: Byte, Short, Int, Long, Float, Double, ByteArray,
 * String, List (of one tag type; an empty one is written as a list of End), Map<String, *> (a compound), IntArray and
 * LongArray. Compounds are written with their keys sorted, so the same content always gives the same bytes; they read
 * back in their order in the file.
 */
object Nbt {
    private const val END = 0
    private const val BYTE = 1
    private const val SHORT = 2
    private const val INT = 3
    private const val LONG = 4
    private const val FLOAT = 5
    private const val DOUBLE = 6
    private const val BYTE_ARRAY = 7
    private const val STRING = 8
    private const val LIST = 9
    private const val COMPOUND = 10
    private const val INT_ARRAY = 11
    private const val LONG_ARRAY = 12

    /** [root] as a compound named "", gzipped: a file. The gzip header holds no time, so the bytes depend on [root] alone. */
    fun gzip(root: Map<String, Any>): ByteArray =
        ByteArrayOutputStream().also { out -> DataOutputStream(GZIPOutputStream(out)).use { write(root, it) } }.toByteArray()

    /** The root compound of gzipped NBT (a file), or of plain NBT. */
    fun read(bytes: ByteArray): Map<String, Any> {
        val gzipped = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val input = if (gzipped) GZIPInputStream(ByteArrayInputStream(bytes)) else ByteArrayInputStream(bytes)
        return DataInputStream(input.buffered()).use { read(it as DataInput) }
    }

    /** [root] as plain NBT, a compound named "" (what a persistent data container serializes to). */
    fun bytes(root: Map<String, Any>): ByteArray = ByteArrayOutputStream().also { out -> DataOutputStream(out).use { write(root, it) } }.toByteArray()

    fun write(root: Map<String, Any>, out: DataOutput) {
        out.writeByte(COMPOUND)
        out.writeUTF("")
        payload(root, out)
    }

    fun read(input: DataInput): Map<String, Any> {
        val type = input.readByte().toInt()
        if (type != COMPOUND) throw ToolError("Not NBT: its root is not a compound (tag type $type)")
        input.readUTF()
        @Suppress("UNCHECKED_CAST")
        return payload(COMPOUND, input, 0) as Map<String, Any>
    }

    private fun type(v: Any): Int = when (v) {
        is Byte, is Boolean -> BYTE
        is Short -> SHORT
        is Int -> INT
        is Long -> LONG
        is Float -> FLOAT
        is Double -> DOUBLE
        is ByteArray -> BYTE_ARRAY
        is String -> STRING
        is List<*> -> LIST
        is Map<*, *> -> COMPOUND
        is IntArray -> INT_ARRAY
        is LongArray -> LONG_ARRAY
        else -> throw IllegalArgumentException("Not an NBT value: ${v.javaClass.name}")
    }

    private fun payload(v: Any, out: DataOutput) {
        when (v) {
            is Boolean -> out.writeByte(if (v) 1 else 0)
            is Byte -> out.writeByte(v.toInt())
            is Short -> out.writeShort(v.toInt())
            is Int -> out.writeInt(v)
            is Long -> out.writeLong(v)
            is Float -> out.writeFloat(v)
            is Double -> out.writeDouble(v)
            is ByteArray -> { out.writeInt(v.size); out.write(v) }
            is String -> out.writeUTF(v)
            is List<*> -> {
                val type = v.firstOrNull()?.let(::type) ?: END
                out.writeByte(type)
                out.writeInt(v.size)
                v.forEach { e ->
                    if (type(e!!) != type) throw IllegalArgumentException("An NBT list holds one type: ${e.javaClass.simpleName} among others")
                    payload(e, out)
                }
            }
            is Map<*, *> -> {
                for (key in v.keys.map { it as String }.sorted()) {
                    val e = v[key] ?: continue
                    out.writeByte(type(e))
                    out.writeUTF(key)
                    payload(e, out)
                }
                out.writeByte(END)
            }
            is IntArray -> { out.writeInt(v.size); v.forEach(out::writeInt) }
            is LongArray -> { out.writeInt(v.size); v.forEach(out::writeLong) }
        }
    }

    private fun payload(type: Int, input: DataInput, depth: Int): Any {
        if (depth > 512) throw ToolError("NBT nested too deep")
        return when (type) {
            BYTE -> input.readByte()
            SHORT -> input.readShort()
            INT -> input.readInt()
            LONG -> input.readLong()
            FLOAT -> input.readFloat()
            DOUBLE -> input.readDouble()
            BYTE_ARRAY -> ByteArray(size(input)).also { input.readFully(it) }
            STRING -> input.readUTF()
            LIST -> {
                val of = input.readByte().toInt()
                List(size(input)) { payload(of, input, depth + 1) }
            }
            COMPOUND -> LinkedHashMap<String, Any>().also { map ->
                while (true) {
                    val t = input.readByte().toInt()
                    if (t == END) break
                    map[input.readUTF()] = payload(t, input, depth + 1)
                }
            }
            INT_ARRAY -> IntArray(size(input)) { input.readInt() }
            LONG_ARRAY -> LongArray(size(input)) { input.readLong() }
            else -> throw ToolError("Not NBT: unknown tag type $type")
        }
    }

    private fun size(input: DataInput): Int = input.readInt().also { if (it < 0 || it > 1 shl 28) throw ToolError("Not NBT: a length of $it") }
}
