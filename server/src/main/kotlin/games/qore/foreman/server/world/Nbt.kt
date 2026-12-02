package games.qore.foreman.server.world

import games.qore.foreman.server.mcp.ToolError
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutput
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Named Binary Tag, Minecraft's binary format, read and written without the server's classes: Foreman's asset files
 * ([AssetFile]) and the block data they carry. Tags are plain values: Byte, Short, Int, Long, Float, Double, ByteArray,
 * String, List (of one tag type; an empty one is written as a list of End), Map<String, *> (a compound), IntArray and
 * LongArray. Compounds are written with their keys sorted, so the same content always gives the same bytes; they read
 * back in their order in the file. Lists of numbers read back as lists over primitive arrays.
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

    /** Bytes of NBT per value read at most, for NBT read with a limit. */
    const val BYTES_PER_VALUE = 16

    /** [root] as a compound named "", gzipped: a file. The gzip header holds no time, so the bytes depend on [root] alone. */
    fun gzip(root: Map<String, Any>): ByteArray =
        ByteArrayOutputStream().also { out -> DataOutputStream(GZIPOutputStream(out)).use { write(root, it) } }.toByteArray()

    /**
     * The root compound of gzipped NBT (a file), or of plain NBT, refused when it holds more than [maxBytes] of NBT once
     * unpacked. Every length is checked against the bytes left before anything is allocated, and the values read against
     * a budget of one per [BYTES_PER_VALUE] bytes of [maxBytes] (a list of empty compounds weighs little in a file, much
     * in memory).
     */
    fun read(bytes: ByteArray, maxBytes: Long = Long.MAX_VALUE): Map<String, Any> {
        val gzipped = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val input = if (gzipped) GZIPInputStream(ByteArrayInputStream(bytes)).buffered() else ByteArrayInputStream(bytes)
        return Reader(input, if (gzipped) maxBytes else minOf(maxBytes, bytes.size.toLong()), maxBytes != Long.MAX_VALUE).root()
    }

    /** [root] as plain NBT, a compound named "" (what a persistent data container serializes to). */
    fun bytes(root: Map<String, Any>): ByteArray = ByteArrayOutputStream().also { out -> DataOutputStream(out).use { write(root, it) } }.toByteArray()

    fun write(root: Map<String, Any>, out: DataOutput) {
        out.writeByte(COMPOUND)
        out.writeUTF("")
        payload(root, out)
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
            is String -> utf(v, out)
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
                    utf(key, out)
                    try {
                        payload(e, out)
                    } catch (x: ToolError) {
                        throw ToolError("$key: ${x.message}")
                    }
                }
                out.writeByte(END)
            }
            is IntArray -> { out.writeInt(v.size); v.forEach(out::writeInt) }
            is LongArray -> { out.writeInt(v.size); v.forEach(out::writeLong) }
        }
    }

    /** [s] as NBT writes text: modified UTF-8 of 65535 bytes at most. */
    private fun utf(s: String, out: DataOutput) {
        val length = s.sumOf { c -> if (c.code in 1..0x7F) 1L else if (c.code <= 0x7FF) 2L else 3L }
        if (length > 65535) throw ToolError("a text of $length bytes, more than NBT holds (65535)")
        out.writeUTF(s)
    }

    /** Smallest payload of a tag of [type], in bytes: what a list of them takes at least per element. */
    private fun least(type: Int) = when (type) {
        BYTE, COMPOUND -> 1
        SHORT, STRING -> 2
        INT, FLOAT, BYTE_ARRAY, INT_ARRAY, LONG_ARRAY -> 4
        LIST -> 5
        LONG, DOUBLE -> 8
        else -> 0
    }

    /** Reads NBT from [input], [limit] bytes of it at most ([budget]: values counted too). */
    private class Reader(input: InputStream, private val limit: Long, budget: Boolean) {
        private val counted = Counted(input, limit)
        private val data = DataInputStream(counted)
        private var values = if (budget) limit / BYTES_PER_VALUE + 64 else Long.MAX_VALUE

        fun root(): Map<String, Any> = data.use {
            val type = data.readByte().toInt()
            if (type != COMPOUND) throw ToolError("Not NBT: its root is not a compound (tag type $type)")
            data.readUTF()
            @Suppress("UNCHECKED_CAST")
            payload(COMPOUND, 0) as Map<String, Any>
        }

        private fun payload(type: Int, depth: Int): Any {
            if (depth > 512) throw ToolError("NBT nested too deep")
            if (--values < 0) throw ToolError("Not NBT: more values than ${limit / BYTES_PER_VALUE} in $limit bytes")
            return when (type) {
                BYTE -> data.readByte()
                SHORT -> data.readShort()
                INT -> data.readInt()
                LONG -> data.readLong()
                FLOAT -> data.readFloat()
                DOUBLE -> data.readDouble()
                BYTE_ARRAY -> ByteArray(size(1)).also { data.readFully(it) }
                STRING -> data.readUTF()
                LIST -> {
                    val of = data.readByte().toInt()
                    val n = size(least(of))
                    if (n > 0 && least(of) == 0) throw ToolError("Not NBT: a list of $n tags of type $of")
                    when (of) {
                        BYTE -> ByteArray(n).also { data.readFully(it) }.asList()
                        SHORT -> ShortArray(n) { data.readShort() }.asList()
                        INT -> IntArray(n) { data.readInt() }.asList()
                        LONG -> LongArray(n) { data.readLong() }.asList()
                        FLOAT -> FloatArray(n) { data.readFloat() }.asList()
                        DOUBLE -> DoubleArray(n) { data.readDouble() }.asList()
                        else -> List(n) { payload(of, depth + 1) }
                    }
                }
                COMPOUND -> LinkedHashMap<String, Any>().also { map ->
                    while (true) {
                        val t = data.readByte().toInt()
                        if (t == END) break
                        map[data.readUTF()] = payload(t, depth + 1)
                    }
                }
                INT_ARRAY -> IntArray(size(4)) { data.readInt() }
                LONG_ARRAY -> LongArray(size(8)) { data.readLong() }
                else -> throw ToolError("Not NBT: unknown tag type $type")
            }
        }

        /** A length read, of elements of at least [each] bytes: refused when they can't fit in the bytes left. */
        private fun size(each: Int): Int {
            val n = data.readInt()
            val left = limit - counted.count
            if (n < 0 || n.toLong() * each > left) throw ToolError("Not NBT: a length of $n, with $left bytes left")
            return n
        }
    }

    /** [input], counted: reading more than [limit] bytes of it is an error. */
    private class Counted(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        var count = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) add(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) add(it.toLong()) }

        override fun skip(n: Long): Long = super.skip(n).also { add(it) }

        private fun add(n: Long) {
            count += n
            if (count > limit) throw ToolError("more than $limit bytes of NBT once unpacked")
        }
    }
}
