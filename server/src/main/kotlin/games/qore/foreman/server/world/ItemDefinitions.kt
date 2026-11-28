package games.qore.foreman.server.world

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.bukkit.inventory.meta.ItemMeta
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d

/**
 * A stack's `custom_model_data`: what item model definitions pick their models by (range_dispatch on its floats,
 * condition on its flags, select on its strings).
 */
class ModelData(val floats: List<Float> = emptyList(), val flags: List<Boolean> = emptyList(), val strings: List<String> = emptyList()) {
    companion object {
        val NONE = ModelData()

        /** [meta]'s, [NONE] without. Main thread. */
        fun of(meta: ItemMeta?): ModelData =
            if (meta == null || !meta.hasCustomModelDataComponent()) NONE
            else meta.customModelDataComponent.let { ModelData(it.floats.toList(), it.flags.toList(), it.strings.toList()) }
    }
}

/**
 * An item model definition (`assets/<ns>/items/<id>.json`'s `model`), read once and evaluated for each stack as the
 * client does ([pick]): every part of a composite, range_dispatch, condition and select on custom_model_data by the
 * stack's values, each node's transformation. What depends on anything else (the holder, time, damage…) shows its
 * default case: a condition's on_false, a select's or range's fallback, else the first that shows a model.
 */
class ItemDefinition private constructor(private val root: Node) {
    /**
     * A model it shows: [id], placed by [local] (its node's transformation and those above; null for none), [number]
     * its own in the definition.
     */
    class Part(val id: String, val local: Matrix4d?, val number: Int)

    /** It shows a model for some stack. */
    val shows get() = root.shows

    /** The models it shows for a stack with [data], in drawing order. */
    fun pick(data: ModelData): List<Part> = ArrayList<Part>().also { root.pick(data, it) }

    companion object {
        fun read(json: JsonObject) = ItemDefinition(Reader().node(json, null))

        /** One showing the model [id] alone. */
        fun of(id: String) = ItemDefinition(Leaf(Part(id, null, 0)))
    }

    private sealed class Node {
        /** It shows a model for some stack. */
        abstract val shows: Boolean
        abstract fun pick(data: ModelData, out: MutableList<Part>)
    }

    /** `model`. */
    private class Leaf(val part: Part) : Node() {
        override val shows get() = true
        override fun pick(data: ModelData, out: MutableList<Part>) { out += part }
    }

    /** `empty`, and what isn't drawn from model files (special renderers). */
    private object Empty : Node() {
        override val shows get() = false
        override fun pick(data: ModelData, out: MutableList<Part>) {}
    }

    private class Composite(val parts: List<Node>) : Node() {
        override val shows = parts.any { it.shows }
        override fun pick(data: ModelData, out: MutableList<Part>) = parts.forEach { it.pick(data, out) }
    }

    /** `condition` on custom_model_data: flags[[index]], false when missing. */
    private class Flag(val index: Int, val onTrue: Node, val onFalse: Node) : Node() {
        override val shows = onTrue.shows || onFalse.shows
        override fun pick(data: ModelData, out: MutableList<Part>) =
            (if (data.flags.getOrNull(index) == true) onTrue else onFalse).pick(data, out)
    }

    /**
     * `range_dispatch` on custom_model_data: floats[[index]] (0 when missing) × [scale] picks the last entry whose threshold
     * ([thresholds], sorted) it reaches, else [fallback].
     */
    private class Range(val index: Int, val scale: Float, val thresholds: FloatArray, val entries: List<Node>, val fallback: Node) : Node() {
        override val shows = fallback.shows || entries.any { it.shows }
        override fun pick(data: ModelData, out: MutableList<Part>) {
            val value = (data.floats.getOrNull(index) ?: 0f) * scale
            val i = if (value.isNaN()) -1 else java.util.Arrays.binarySearch(thresholds, value).let { if (it >= 0) it else -it - 2 }
            (if (i >= 0) entries[i] else fallback).pick(data, out)
        }
    }

    /** `select` on custom_model_data: the case of strings[[index]], else [fallback]. */
    private class Select(val index: Int, val cases: Map<String, Node>, val fallback: Node) : Node() {
        override val shows = fallback.shows || cases.values.any { it.shows }
        override fun pick(data: ModelData, out: MutableList<Part>) =
            (data.strings.getOrNull(index)?.let { cases[it] } ?: fallback).pick(data, out)
    }

    /** Reads a definition's nodes, numbering its models: what a stack shows is told apart by those numbers. */
    private class Reader {
        private var numbered = 0

        /** [json] under nodes whose transformations make [parent]. */
        fun node(json: JsonObject, parent: Matrix4d?): Node {
            val local = transformation(json.get("transformation"))?.let { t -> parent?.let { Matrix4d(it).mul(t) } ?: t } ?: parent
            fun child(e: JsonElement?) = if (e is JsonObject) node(e, local) else Empty
            val byData = json.get("property")?.asString?.removePrefix("minecraft:") == "custom_model_data"
            val index = json.get("index")?.asInt ?: 0
            return when (json.get("type")?.asString?.removePrefix("minecraft:")) {
                "model" -> json.get("model")?.asString?.let { Leaf(Part(it, local, numbered++)) } ?: Empty
                "composite" -> Composite(json.getAsJsonArray("models")?.map { child(it) }.orEmpty())
                "condition" -> {
                    val onTrue = child(json.get("on_true"))
                    val onFalse = child(json.get("on_false"))
                    if (byData) Flag(index, onTrue, onFalse) else shown(onFalse, onTrue)
                }

                "range_dispatch" -> {
                    val entries = json.getAsJsonArray("entries")?.map { it.asJsonObject }.orEmpty().sortedBy { it.get("threshold")?.asFloat ?: 0f }
                    val models = entries.map { child(it.get("model")) }
                    val thresholds = FloatArray(entries.size) { entries[it].get("threshold")?.asFloat ?: 0f }
                    val fallback = json.get("fallback")?.let { child(it) }
                    // No fallback shows the missing model in game: its first entry here.
                    if (byData) Range(index, json.get("scale")?.asFloat ?: 1f, thresholds, models, fallback ?: shown(*models.toTypedArray()))
                    else shown(fallback, *models.toTypedArray())
                }

                "select" -> {
                    val cases = LinkedHashMap<String, Node>()
                    json.getAsJsonArray("cases")?.forEach { c ->
                        val case = c.asJsonObject
                        val model = child(case.get("model"))
                        val values = case.get("when") ?: return@forEach
                        (if (values.isJsonArray) values.asJsonArray.map { it.asString } else listOf(values.asString)).forEach { cases.putIfAbsent(it, model) }
                    }
                    val fallback = json.get("fallback")?.let { child(it) }
                    if (byData) Select(index, cases, fallback ?: shown(*cases.values.toTypedArray()))
                    else shown(fallback, *cases.values.toTypedArray())
                }

                else -> Empty
            }
        }

        /** The first of [nodes] that shows a model. */
        private fun shown(vararg nodes: Node?): Node = nodes.firstOrNull { it != null && it.shows } ?: Empty

        /** A node's `transformation`: a 16-number row-major matrix, or translation, left_rotation, scale, right_rotation. */
        private fun transformation(e: JsonElement?): Matrix4d? {
            if (e == null || e.isJsonNull) return null
            if (e.isJsonArray) return e.asJsonArray.takeIf { it.size() == 16 }?.let { a -> Matrix4d().set(DoubleArray(16) { a[it].asDouble }).transpose() }
            val o = e.asJsonObject
            fun vec(name: String, default: Double) = o.getAsJsonArray(name)?.let { Vector3d(it[0].asDouble, it[1].asDouble, it[2].asDouble) } ?: Vector3d(default)
            return Matrix4d().translate(vec("translation", 0.0)).rotate(rotation(o.get("left_rotation"))).scale(vec("scale", 1.0)).rotate(rotation(o.get("right_rotation")))
        }

        /** A quaternion `[x, y, z, w]`, or `{angle (radians), axis}`. */
        private fun rotation(e: JsonElement?): Quaterniond = when {
            e == null || e.isJsonNull -> Quaterniond()
            e.isJsonArray -> e.asJsonArray.let { Quaterniond(it[0].asDouble, it[1].asDouble, it[2].asDouble, it[3].asDouble).normalize() }
            else -> e.asJsonObject.let { o ->
                val axis = o.getAsJsonArray("axis")
                Quaterniond().fromAxisAngleRad(axis[0].asDouble, axis[1].asDouble, axis[2].asDouble, o.get("angle").asDouble)
            }
        }
    }
}
