package games.qore.foreman.server.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.api.ForemanTool
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.Base64
import java.util.UUID

/** An error the model can act on: returned as an `isError` tool result instead of a JSON-RPC error. */
class ToolError(message: String) : Exception(message)

class Tool(
    val name: String,
    val description: String,
    val schema: JsonObject,
    /** Tools that change the world are announced in game. */
    val modifies: Boolean = false,
    /** Who publishes it: Foreman, or the plugin that registered it through the tool API. */
    val provider: String = "Foreman",
    /** Its schema declares the agent's `actor` itself ([Call.SCHEMA]): undo and history, which read the agent's history. */
    actor: Boolean = false,
    val handler: (Args) -> ToolResult,
) {
    /** A Foreman tool: built-in tools are named by [ForemanTool], which the client knows too. */
    constructor(
        tool: ForemanTool, description: String, schema: JsonObject, modifies: Boolean = false, provider: String = "Foreman", actor: Boolean = false,
        handler: (Args) -> ToolResult,
    ) : this(tool.id, description, schema, modifies, provider, actor, handler)

    /**
     * Whether its calls' `actor` argument is the agent's name ([Call.actor]): where the dispatcher adds it (tools that
     * change the world, unless they have an `actor` of their own) and where the tool declares it.
     */
    val takesActor: Boolean = actor || modifies && schema.getAsJsonObject("properties")?.has("actor") != true
}

/**
 * The tools the MCP server offers: Foreman's own and those other plugins publish ([games.qore.foreman.server.api.ForemanTools]),
 * those [allowed] only (the server's features).
 */
class ToolRegistry(private val allowed: (Tool) -> Boolean = { true }) {
    private val tools = java.util.concurrent.ConcurrentHashMap<String, Tool>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun add(tool: Tool) {
        if (!allowed(tool)) return
        tools[tool.name] = tool
        changed()
    }

    fun remove(name: String) = tools.remove(name)?.also { changed() }

    fun removeProvider(provider: String) = tools.values.removeIf { it.provider == provider }.also { if (it) changed() }

    /** Calls [listener] after each change (a tool added, replaced or removed), on the thread that made it. */
    fun onChange(listener: () -> Unit) {
        listeners += listener
    }

    private fun changed() = listeners.forEach { it() }

    operator fun get(name: String?): Tool? = name?.let { tools[it] }

    /** Foreman's first, then by provider and name. */
    fun all(): List<Tool> = tools.values.sortedWith(compareBy({ it.provider != "Foreman" }, { it.provider }, { it.name }))

    val size get() = tools.size
}

class ToolResult(val content: List<JsonObject>, val isError: Boolean = false) {
    /**
     * This result telling the undo steps [ids] its call recorded, which `undo {changes}` takes back alone: a line after
     * its text, or `undo_changes` in an answer asked as JSON (an object).
     */
    fun withChanges(ids: Collection<Long>): ToolResult {
        if (ids.isEmpty()) return this
        val first = content.firstOrNull()?.takeIf { it.get("type")?.asString == "text" }
        val text = first?.get("text")?.asString
        val json = text?.takeIf { it.startsWith("{") }?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
        val noted = when {
            json != null -> textBlock(GSON.toJson(json.apply { add("undo_changes", JsonArray().apply { ids.forEach { add(it) } }) }))
            text != null -> textBlock("$text\n${changesLine(ids)}")
            else -> return ToolResult(content + textBlock(changesLine(ids)), isError)
        }
        return ToolResult(listOf(noted) + content.drop(1), isError)
    }

    companion object {
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        /** `Change #41 (undo {changes: [41]} takes it back alone)`. */
        fun changesLine(ids: Collection<Long>): String {
            val list = ids.joinToString(", ")
            return if (ids.size == 1) "Change #$list (undo {changes: [$list]} takes it back alone)"
            else "Changes ${ids.joinToString(", ") { "#$it" }} (undo {changes: [$list]} takes them back alone)"
        }

        fun text(text: String) = ToolResult(listOf(textBlock(text)))

        fun error(text: String) = ToolResult(listOf(textBlock(text)), isError = true)

        /** A caption followed by several images. */
        fun images(caption: String, pngs: List<ByteArray>) = ToolResult(listOf(textBlock(caption)) + pngs.map { imageBlock(it) })

        private fun imageBlock(png: ByteArray) = JsonObject().apply {
            addProperty("type", "image")
            addProperty("mimeType", "image/png")
            addProperty("data", Base64.getEncoder().encodeToString(png))
        }

        fun image(png: ByteArray, caption: String) = ToolResult(listOf(textBlock(caption), imageBlock(png)))

        private fun textBlock(text: String) = JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", text)
        }
    }
}

/** The player whose personal token made a call, or who ran a command; [CONSOLE] for the console and the server's token. */
data class Caller(val id: UUID, val name: String) {
    val isConsole get() = id == CONSOLE.id

    companion object {
        val CONSOLE = Caller(UUID(0L, 0L), "console")

        /** The player who ran a command, else [CONSOLE]. */
        fun of(sender: CommandSender): Caller = (sender as? Player)?.let { Caller(it.uniqueId, it.name) } ?: CONSOLE

        private val current = ThreadLocal<Caller?>()
        private val call = ThreadLocal<Call?>()

        /** Whom the code on this thread acts for: set around each tool call, carried to the main thread by `Sync.main`. Null for the console. */
        fun current(): Caller? = current.get()

        /** The tool call the code on this thread works for, carried with [current]; null outside one (commands, tasks). */
        fun call(): Call? = call.get()

        /** Runs [block] acting for [caller] (null: the console), in the thread's tool call. */
        fun <T> acting(caller: Caller?, block: () -> T): T = acting(caller, call.get(), block)

        /** Runs [block] acting for [caller] in the tool call [call]. */
        fun <T> acting(caller: Caller?, call: Call?, block: () -> T): T {
            val before = current.get()
            val beforeCall = this.call.get()
            current.set(caller)
            this.call.set(call)
            try {
                return block()
            } finally {
                current.set(before)
                this.call.set(beforeCall)
            }
        }
    }
}

/**
 * A tool call, for the undo history: who made it within its caller's token, and the changes it recorded. Agents sharing
 * one token, even one connection, keep apart by naming themselves ([actor]); a session of the server's token is apart
 * from the others ([session]).
 */
class Call(
    /** The name the agent gave itself (the `actor` argument), else null. */
    val actor: String? = null,
    /** The name of the MCP session it came in, for sessions of the server's token. */
    val session: String? = null,
) {
    /** Whose history its changes go into, within its caller's: the [actor]'s, else the [session]'s, else the caller's own. */
    val history: String? get() = actor ?: session

    /** The ids of the undo steps it recorded, oldest first (kept up to date when steps are joined or reverted). */
    val recorded: MutableSet<Long> = java.util.concurrent.CopyOnWriteArraySet()

    companion object {
        private val NAME = Regex("""[\p{L}\p{N}][\p{L}\p{N} _.#:@-]{0,39}""")

        /** The `actor` argument of [arguments], checked: null when it isn't given. */
        fun actor(arguments: JsonObject): String? {
            val e = arguments.get("actor")?.takeUnless { it.isJsonNull } ?: return null
            val name = (if (e.isJsonPrimitive) e.asString else null)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!NAME.matches(name)) throw ToolError("Invalid argument 'actor': a name of up to 40 letters, digits, spaces and - _ . # : @, got $e")
            return name
        }

        /** A session's name: its client's ([client], from `initialize`), and the start of its [id] to tell two of a client apart. */
        fun sessionName(client: String?, id: String): String =
            (client?.replace(Regex("""[^\p{L}\p{N} _.:@-]"""), "-")?.trim('-', ' ')?.take(24)?.ifEmpty { null } ?: "mcp") + "#" + id.take(4)

        /** The `actor` property the dispatcher adds to the tools that change the world. */
        val SCHEMA: JsonObject = SchemaBuilder.type("string").apply {
            addProperty(
                "description",
                "Your name as an agent (e.g. `roof-builder`), the same on every call: your changes go into your own undo history, " +
                    "apart from other agents sharing this connection",
            )
        }
    }
}

/** Typed access to `tools/call` arguments. Missing or malformed values throw a [ToolError] naming the argument. */
class Args(val json: JsonObject) {
    /** The player whose token made the call (per-player tokens of the bridge), or null for the server's token. */
    var caller: Caller? = null

    /** The tool call it came with (its actor, the changes it recorded), or null for arguments made in code. */
    var call: Call? = null

    fun has(name: String) = json.has(name) && !json.get(name).isJsonNull

    private fun get(name: String): JsonElement =
        if (has(name)) json.get(name) else throw ToolError("Missing argument '$name'")

    private fun <T> parse(name: String, convert: (JsonElement) -> T): T =
        try {
            convert(get(name))
        } catch (e: ToolError) {
            throw e
        } catch (e: Exception) {
            throw ToolError("Invalid argument '$name': ${json.get(name)}")
        }

    fun int(name: String): Int = parse(name) { it.asInt }
    fun int(name: String, default: Int): Int = if (has(name)) int(name) else default
    fun double(name: String, default: Double): Double = if (has(name)) parse(name) { it.asDouble } else default
    fun string(name: String): String = parse(name) { it.asString }
    fun string(name: String, default: String?): String? = if (has(name)) string(name) else default
    fun bool(name: String, default: Boolean): Boolean = if (has(name)) parse(name) { it.asBoolean } else default
    fun array(name: String): JsonArray = parse(name) { it.asJsonArray }
    fun obj(name: String): JsonObject = parse(name) { it.asJsonObject }

    fun vec(name: String): BlockVector3 = parse(name) { vecOf(it) }
    fun vec(name: String, default: BlockVector3?): BlockVector3? = if (has(name)) vec(name) else default

    /** [x, y, z] with decimals allowed (camera positions). */
    fun point(name: String): DoubleArray = parse(name) { e ->
        val a = e.asJsonArray
        if (a.size() != 3) throw ToolError("Expected [x, y, z], got $e")
        doubleArrayOf(a[0].asDouble, a[1].asDouble, a[2].asDouble)
    }

    fun strings(name: String): List<String> = if (has(name)) parse(name) { e -> e.asJsonArray.map { it.asString } } else emptyList()

    /** A number with decimals, or null when it isn't given. */
    fun float(name: String): Float? = if (has(name)) parse(name) { it.asFloat } else null

    companion object {
        fun vecOf(element: JsonElement): BlockVector3 {
            val a = element.asJsonArray
            if (a.size() != 3) throw ToolError("Expected [x, y, z], got $element")
            return BlockVector3.at(a[0].asInt, a[1].asInt, a[2].asInt)
        }
    }
}

/** Builds the JSON schema of a tool's input. */
class SchemaBuilder {
    private val properties = JsonObject()
    private val required = JsonArray()

    fun prop(name: String, schema: JsonObject, description: String, required: Boolean = true) {
        schema.addProperty("description", description)
        properties.add(name, schema)
        if (required) this.required.add(name)
    }

    fun int(name: String, description: String, required: Boolean = true) = prop(name, type("integer"), description, required)
    fun number(name: String, description: String, required: Boolean = true) = prop(name, type("number"), description, required)
    fun string(name: String, description: String, required: Boolean = true) = prop(name, type("string"), description, required)
    fun bool(name: String, description: String, required: Boolean = true) = prop(name, type("boolean"), description, required)
    fun vec(name: String, description: String, required: Boolean = true) = prop(name, vecSchema(), description, required)

    fun enum(name: String, values: List<String>, description: String, required: Boolean = true) =
        prop(name, type("string").apply { add("enum", JsonArray().apply { values.forEach { add(it) } }) }, description, required)

    fun strings(name: String, description: String, required: Boolean = true) =
        prop(name, type("array").apply { add("items", type("string")) }, description, required)

    fun array(name: String, items: JsonObject, description: String, required: Boolean = true) =
        prop(name, type("array").apply { add("items", items) }, description, required)

    /** `render` and `mark` of the tools that change the world: check and name the result in the same call. */
    fun resultOptions() {
        enum("render", listOf("top", "slope", "plan", "iso_se", "iso_sw", "iso_ne", "iso_nw"), "Also return an image of the changed box from this view, instead of a separate render call", required = false)
        string("mark", "Also save the changed box as a mark with this name", required = false)
    }

    fun build() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", properties)
        add("required", required)
    }

    companion object {
        fun type(type: String) = JsonObject().apply { addProperty("type", type) }

        fun vecSchema() = type("array").apply {
            add("items", type("integer"))
            addProperty("minItems", 3)
            addProperty("maxItems", 3)
        }

        /** [x, y, z] with decimals. */
        fun pointSchema() = type("array").apply {
            add("items", type("number"))
            addProperty("minItems", 3)
            addProperty("maxItems", 3)
        }
    }
}

fun schema(block: SchemaBuilder.() -> Unit) = SchemaBuilder().apply(block).build()
