package games.qore.foreman.server.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import games.qore.foreman.api.ForemanTool
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.Tool
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.mcp.ToolResult
import games.qore.foreman.server.mcp.schema
import games.qore.foreman.server.world.AreaAssets
import games.qore.foreman.server.world.AssetFile
import games.qore.foreman.server.world.AssetFiles
import java.io.File

/** Asset files ([AssetFile]): an asset area with everything in it, written to the library and built from it in any world. */
object AssetFileTools {
    fun all(plugin: Foreman) = listOf(
        Tool(
            ForemanTool.EXPORT_ASSET,
            "Writes an asset area into one file of the asset library (`.fasset`, gzipped NBT): its blocks inside its parts " +
                "(block entities included), plugins' block data, entities (displays, markers, frames, armor stands…), furniture, " +
                "points and areas, its note, tags and data, and its nested copies with the asset areas they copy embedded, so " +
                "the file stands alone. To move an asset to another world or server, keep it in git or back it up: the same " +
                "asset always gives the same bytes. Returns the file's path in the library and its size and what it holds; " +
                "import_asset builds it. Limited to max-edit-blocks per asset.",
            schema {
                string("name", "Asset area id from list_assets (area:<world>/<area>)")
                string("file", "Where in the asset library, folders with / (default: the area's name); .fasset is added. An existing file is replaced", required = false)
            },
        ) { args -> export(plugin, args) },

        Tool(
            ForemanTool.IMPORT_ASSET,
            "Builds an asset file of the library (list_assets lists them as files to import) in a world as an asset area of its " +
                "own: its blocks (air included, inside its parts), block data, entities, furniture, points and areas, the area " +
                "tagged asset with the file's note, tags and data, and its nested copies as copies of the assets the file embeds: " +
                "one this server has (same id) is linked to (it says when its content differs), one it lacks is imported first " +
                "beside it, east of it in a row, where nothing stands. `position` is where its origin goes (its bottom center, or its anchor), as paste_asset. " +
                "Refused onto an existing area's name (replace) or where something stands (allow_overlap). One undo step.",
            schema {
                string("file", "An asset file of the library, its path as list_assets gives it (.fasset optional)")
                vec("position", "Where its bottom center (or its anchor) goes [x, y, z]")
                string("name", "Name of the asset area it becomes (default: its name in the file)", required = false)
                bool("replace", "Take the name of an area that has it in that world: that area becomes this asset (what stood in its boxes stays as it is) (default false)", required = false)
                bool("allow_overlap", "Build over blocks, entities, assets, claims and copies standing there (default false)", required = false)
                resultOptions()
                string("world", "World name", required = false)
            },
            modifies = true,
        ) { args -> import(plugin, args) },
    )

    private fun export(plugin: Foreman, args: Args): ToolResult {
        val area = AreaAssets.get(plugin.worlds, args.string("name"))
        val file = plugin.assets.file(args.string("file", null) ?: area.name)
        val export = AssetFiles.export(plugin, area, plugin.limits.maxEditBlocks.toLong())
        val bytes = export.file.bytes(limits(plugin))
        val before = if (file.exists()) file.readBytes() else null
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        val main = export.file.asset
        val embedded = export.file.embedded.values.sortedBy { it.id }
        return ToolResult.text(
            "Exported ${main.id} to ${plugin.assets.path(file)} (${size(bytes.size.toLong())}" +
                (if (before == null) "" else if (before.contentEquals(bytes)) ", the same bytes as the file it replaced" else ", replacing a different file") + "): " +
                holds(main) + "." +
                (if (embedded.isEmpty()) "" else "\nEmbedded (the assets its nested copies copy): " + embedded.joinToString("; ") { "${it.id}: ${holds(it)}" } + ".") +
                (if (export.missing.isEmpty()) "" else "\nNot embedded: " + export.missing.entries.joinToString("; ") { (id, why) -> "$id ($why)" } + ".")
        )
    }

    private fun import(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val path = args.string("file")
        val file = plugin.assets.file(path)
        if (!file.isFile) throw ToolError("No asset file ${plugin.assets.path(file)} in the library (list_assets lists them)")
        val asset = AssetFile.read(file, limits(plugin))
        val position = args.vec("position")
        val name = args.string("name", null) ?: asset.asset.name
        if (!name.matches(Regex("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*"))) throw ToolError("An asset's name is letters, digits, _ . - and /: '$name'")
        val allow = args.bool("allow_overlap", false)
        AssetFiles.parts(asset.asset, position).forEach { QualityTools.guard(plugin, world, it, name, allow) }
        val imported = AssetFiles.import(plugin, asset, world, position, name, args.bool("replace", false), allow)
        val main = imported.main
        val text = "Imported ${plugin.assets.path(file)} as ${AreaAssets.id(main.area)}: it occupies ${main.box.describe()}" +
            (if (main.area.boxes.size > 1) " in ${main.area.boxes.size} parts (${main.area.boxes.joinToString(", ") { it.describe() }})" else "") +
            ", ${imported.blocks} blocks written" + built(main).joinToString("") { ", $it" } + "." +
            (if (imported.fates.isEmpty()) "" else "\nAssets its copies copy: " + imported.fates.joinToString("; ") { "${it.asset} ${it.how}" } + ".") +
            imported.beside.joinToString("") { b -> "\nBeside it, ${AreaAssets.id(b.area)}: " + (built(b).ifEmpty { listOf("blocks only") }).joinToString(", ") + "." } +
            (listOf(main) + imported.beside).flatMap { it.renamed }.let { if (it.isEmpty()) "" else "\nAreas renamed (their names were taken): ${it.joinToString(", ")}." }
        return InspectTools.result(plugin, world, text, imported.beside.fold(main.box) { a, b -> a.union(b.box) }, args, AreaAssets.id(main.area))
    }

    /** What an asset file may weigh and hold on this server (config.yml `limits`). */
    private fun limits(plugin: Foreman) = AssetFile.Limits(plugin.limits.maxAssetFileBytes, plugin.limits.maxAssetDataBytes, plugin.limits.maxEditBlocks.toLong())

    /** What [b] brought, in words. */
    private fun built(b: AssetFiles.Built): List<String> = listOfNotNull(
        b.entities.takeIf { it > 0 }?.let { "$it entities (displays, markers, item frames…)" },
        (b.furniture + b.replaced).takeIf { it > 0 }?.let { "$it furniture" + if (b.replaced > 0) " (${b.replaced} placed again: the provider didn't take the copies in)" else "" },
        b.lost.takeIf { it > 0 }?.let { "$it furniture that could not be placed (obstructed)" },
        b.kept.takeIf { it > 0 }?.let { "$it furniture kept as their entities (no furniture provider here: its plugin may take them in as they load)" },
        b.blockData.takeIf { it > 0 }?.let { "$it block data entries" },
        b.points.takeIf { it > 0 }?.let { "$it points" },
        b.areas.takeIf { it.isNotEmpty() }?.let { "${it.size} areas (${it.joinToString(", ")})" },
        b.instances.takeIf { it.isNotEmpty() }?.let { "${it.size} nested copies (${it.joinToString(", ") { c -> "${c.id} of ${c.asset}" }})" },
    )

    /** What [c] holds, in words. */
    private fun holds(c: AssetFile.Content): String =
        "${c.size.x()}x${c.size.y()}x${c.size.z()}" + (if (c.parts.size > 1) " in ${c.parts.size} parts" else "") +
            ", ${c.solid} blocks (${c.palette.size} states)" + listOfNotNull(
                c.blockEntities.size.takeIf { it > 0 }?.let { "$it block entities" },
                c.blockData.size.takeIf { it > 0 }?.let { "$it block data entries" },
                c.entities.size.takeIf { it > 0 }?.let { "$it entities" },
                c.furniture.size.takeIf { it > 0 }?.let { "$it furniture" },
                c.points.size.takeIf { it > 0 }?.let { "$it points" },
                c.areas.size.takeIf { it > 0 }?.let { "$it areas" },
                c.copies.size.takeIf { it > 0 }?.let { "$it nested copies" },
            ).joinToString("") { ", $it" }

    private fun size(bytes: Long) = if (bytes < 1024) "$bytes bytes" else if (bytes < 1024 * 1024) "%.1f KB".format(bytes / 1024.0) else "%.1f MB".format(bytes / 1048576.0)

    // ---- Listing -----------------------------------------------------------------------------------------------------

    /** What list_assets tells of an asset file. */
    class Summary(val path: String, val content: AssetFile.Content, val embedded: List<String>, val bytes: Long)

    private val summaries = HashMap<String, Pair<Long, Summary?>>()

    /** The library's asset files, read again when they change; unreadable ones (or over the limits) left out. */
    fun summaries(plugin: Foreman): List<Summary> = plugin.assets.files().mapNotNull { (path, file) ->
        val stamp = file.lastModified() xor file.length()
        synchronized(summaries) { summaries[path]?.takeIf { it.first == stamp } }?.second ?: read(plugin, path, file).also { synchronized(summaries) { summaries[path] = stamp to it } }
    }

    private fun read(plugin: Foreman, path: String, file: File): Summary? =
        runCatching { AssetFile.read(file, limits(plugin)).let { Summary(path, it.asset, it.embedded.keys.sorted(), file.length()) } }.getOrNull()

    /** [s] as a line of list_assets. */
    fun line(s: Summary): String {
        val c = s.content
        return "${s.path} (file to import: import_asset) ${c.size.x()}x${c.size.y()}x${c.size.z()}" + (if (c.parts.size > 1) " in ${c.parts.size} parts" else "") +
            (if (c.tags.isNotEmpty()) " [${c.tags.joinToString(", ")}]" else "") +
            listOfNotNull(
                c.furniture.size.takeIf { it > 0 }?.let { "$it furniture" }, c.entities.size.takeIf { it > 0 }?.let { "$it entities" },
                s.embedded.size.takeIf { it > 0 }?.let { "$it assets embedded" },
            ).let { if (it.isEmpty()) "" else " " + it.joinToString(", ") } +
            " — ${c.id}" + (if (c.note.isNotEmpty()) ": ${c.note}" else "")
    }

    fun json(s: Summary) = JsonObject().apply {
        val c = s.content
        addProperty("id", s.path)
        addProperty("source", "fasset")
        addProperty("asset", c.id)
        add("size", JsonArray().apply { add(c.size.x()); add(c.size.y()); add(c.size.z()) })
        addProperty("parts", c.parts.size)
        add("tags", JsonArray().apply { c.tags.forEach { add(it) } })
        addProperty("description", c.note)
        addProperty("furniture", c.furniture.size)
        addProperty("entities", c.entities.size)
        add("embedded", JsonArray().apply { s.embedded.forEach { add(it) } })
        addProperty("bytes", s.bytes)
    }
}
