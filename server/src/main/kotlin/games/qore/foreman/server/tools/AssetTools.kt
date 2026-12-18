package games.qore.foreman.server.tools

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard
import com.sk89q.worldedit.function.operation.ForwardExtentCopy
import com.sk89q.worldedit.function.operation.Operations
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.transform.AffineTransform
import com.sk89q.worldedit.regions.CuboidRegion
import com.sk89q.worldedit.session.ClipboardHolder
import games.qore.foreman.api.ForemanTool
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.api.FurnitureType
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.SchemaBuilder
import games.qore.foreman.server.mcp.Tool
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.mcp.ToolResult
import games.qore.foreman.server.mcp.schema
import games.qore.foreman.server.world.Blocks
import games.qore.foreman.server.world.Camera
import games.qore.foreman.server.world.Carriers
import games.qore.foreman.server.world.Renderer
import games.qore.foreman.server.world.TallTrees
import games.qore.foreman.server.world.Box
import games.qore.foreman.server.world.AreaAssets
import games.qore.foreman.server.world.Arrange
import games.qore.foreman.server.world.Assets
import games.qore.foreman.server.world.Checks
import games.qore.foreman.server.world.Displays
import games.qore.foreman.server.world.Grid
import games.qore.foreman.server.world.ModelChecks
import games.qore.foreman.server.world.Models
import games.qore.foreman.server.world.Walk
import games.qore.foreman.server.world.Change
import games.qore.foreman.server.world.Chunks
import games.qore.foreman.server.world.Clipboards
import games.qore.foreman.server.world.EditScope
import games.qore.foreman.server.world.Edits
import games.qore.foreman.server.world.Fingerprints
import games.qore.foreman.server.world.Furniture
import games.qore.foreman.server.world.Instance
import games.qore.foreman.server.world.Library
import games.qore.foreman.server.world.Locks
import games.qore.foreman.server.world.Placement
import games.qore.foreman.server.world.Sync
import games.qore.foreman.server.mcp.Caller
import org.bukkit.Bukkit
import org.bukkit.block.BlockFace
import org.bukkit.configuration.file.YamlConfiguration
import org.joml.Vector3d
import java.io.File
import kotlin.math.hypot
import kotlin.math.max

object AssetTools {
    fun all(plugin: Foreman) = listOf(
        Tool(
            ForemanTool.LIST_ASSETS,
            "Lists the asset library: schematics (houses, stalls, trees, rocks, ruins…), WorldEdit's schematics (fawe/…) " +
                "and areas tagged `asset` in the loaded worlds (area:<world>/<area>, with their furniture and display " +
                "entities): name, category, size [x, y, z], main blocks, tags, description. An asset area of several boxes " +
                "says how many parts: only what is inside them is the asset (counted, previewed, pasted); an anchored one, " +
                "its anchor (the block pastes put at their position). Asset files " +
                "(.fasset, export_asset) are listed as files to import (import_asset). Run index_assets after adding schematics.",
            schema {
                string("filter", "Only names, tags, blocks or descriptions containing this text", required = false)
                enum("category", listOf("tree", "plant", "rock", "ruin", "structure"), "Only this category", required = false)
                enum("format", listOf("text", "json"), "text (default), or json for programs: an array of {id, source: area|file|fasset, " +
                    "world?, size?, parts?, origin? (the block pastes put at their position, from the min corner), anchor? (world), tags, description, category?, blocks?, furniture?, displays?, entities?, asset?, embedded?, bytes?}", required = false)
            },
        ) { args -> listAssets(plugin, args) },

        Tool(
            ForemanTool.INDEX_ASSETS,
            "Reads the schematics not indexed yet (or changed since): size, main blocks and a guessed category (tree, " +
                "plant, rock, ruin, structure) for list_assets and scatter_assets. A <name>.yml next to a schematic " +
                "(description, tags, category) overrides the guess.",
            schema { bool("all", "Read every schematic again (default false)", required = false) },
        ) { args ->
            val n = plugin.assets.reindex(args.bool("all", false))
            val counts = plugin.assets.list().groupingBy { it.category ?: "unreadable" }.eachCount()
            ToolResult.text("Indexed $n schematics. Library: " + counts.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.value} ${it.key}" })
        },

        Tool(
            ForemanTool.PREVIEW_ASSET,
            "Renders an asset alone, textured: a schematic, or an asset area (the blocks of its parts, nothing around " +
                "them, with its furniture and display entities). One image from four sides (front-left, front-right, back, above; its " +
                "north is the front), or with `views` that many square images around it, the first from the front-left " +
                "(views 1: a thumbnail). Look before pasting or scattering it.",
            schema {
                string("name", "Asset name or area id from list_assets")
                int("views", "Separate images evenly spaced around it at one elevation, clockwise seen from above (1 to 16)", required = false)
                int("size", "With views: each image's side in pixels (default 256, at most 512)", required = false)
            },
        ) { args -> preview(plugin, args) },

        Tool(
            ForemanTool.SCATTER_ASSETS,
            "Scatters schematics (rocks, ruins, bushes, trees…) and tall trees over an area, each on the ground: on " +
                "natural ground only, not on water, roads, builds or slopes steeper than max_step, clear of claims, " +
                "spaced, randomly turned. One undo step. Items: asset names, `category:<tree|plant|rock|ruin|structure>` " +
                "for all of a category, or `tree:<tall_spruce|tall_birch|tall_oak|snag>` (tall trees, for places " +
                "players walk); append `*<weight>` to weigh one (`tree:tall_spruce*3`).",
            schema {
                vec("from", "A corner of the area (y is ignored)")
                vec("to", "The opposite corner")
                strings("items", "What to scatter (see above)")
                number("density", "Items per 100 blocks² (default 1)", required = false)
                int("count", "Exactly this many at most, instead of density", required = false)
                number("spacing", "Minimum distance between items, edge to edge (default 2)", required = false)
                int("max_step", "Most the ground may vary under an item, in blocks (default 2)", required = false)
                int("sink", "Blocks sunk into the ground besides the ground layers saved with an asset, which are always sunk (default 0; 1 for rocks and ruins)", required = false)
                string("avoid", "Surface blocks to keep off besides builds and water (default dirt_path,gravel,coarse_dirt,*_slab,*_stairs)", required = false)
                array("keep_clear", SchemaBuilder.type("array"), "Boxes [[x, y, z], [x, y, z]] to keep empty", required = false)
                int("seed", "Random seed (default from the area)", required = false)
                resultOptions()
                string("world", "World name", required = false)
            },
            modifies = true,
        ) { args -> scatter(plugin, args) },

        Tool(
            ForemanTool.PASTE_ASSET,
            "Pastes an asset of the library, a schematic or an asset area (its blocks with their block data, furniture, " +
                "entities (displays, markers, item frames, armor stands…), and the points and areas inside it, into any loaded world). " +
                "An asset area of several boxes (its parts: a building and its porch, the ground they stood on left out) " +
                "pastes only inside them: the ground around and between them stays as it is. `position` is where the " +
                "bottom-center of the asset goes (put y on the ground surface + 1 for a build standing on it), or its " +
                "anchor when its area has one (list_assets says it); `mirror` " +
                "flips it east-west first, so with `rotate` it takes any of 8 orientations. Records an instance " +
                "(list_instances); the instances lying in an asset area become copies nested in it (`<id>/<theirs>`), which " +
                "follow their own asset (sync_asset). One undo step. Returns the box it occupies: then run foundation / " +
                "blend_terrain on it and render to check. `clipboard` pastes your clipboard (copy_region; `clipboard:<player>` " +
                "a player's): a detached copy, with no asset to follow.",
            schema {
                string("name", "Asset name or area id from list_assets, or clipboard")
                vec("position", "Where its bottom center (or its anchor) goes [x, y, z]")
                int("rotate", "Clockwise degrees seen from above: 0, 90, 180, 270 (default 0)", required = false)
                bool("mirror", "Mirror it east-west (x negated about its bottom center) before the turn: stairs, doors and rails flip as WorldEdit flips them, displays keep their model unmirrored (default false)", required = false)
                bool("ignore_air", "Keep existing blocks where the asset has air (default true). false writes its air too, inside its parts only, and its syncs do the same", required = false)
                string("claim", "Claim the pasted box (each of its parts) under this name; fails if it overlaps another claim", required = false)
                bool("allow_overlap", "Allow pasting into other claims (default false)", required = false)
                enum("format", listOf("text", "json"), "text (default), or json: the instance (as list_instances gives it) with blocks, displays, furniture, block_data counts and the nested copies' ids (children)", required = false)
                resultOptions()
                string("world", "World name", required = false)
            },
            modifies = true,
        ) { args -> paste(plugin, args) },

        Tool(
            ForemanTool.SAVE_ASSET,
            "Saves a box of the world into the library, e.g. a build you made and want to reuse.",
            schema {
                string("name", "Lowercase name, folders with /, e.g. houses/fisher_hut")
                vec("from", "A corner")
                vec("to", "The opposite corner")
                string("description", "What it is and how to use it", required = false)
                strings("tags", "Tags (style, type, zone…)", required = false)
                string("world", "World name", required = false)
            },
        ) { args ->
            val world = plugin.world(args.string("world", null))
            val box = Box.of(args.vec("from"), args.vec("to")).requireVolume(plugin.limits.maxEditBlocks.toLong(), "save_asset")
            saveBox(plugin, world, box, args.string("name"), args.string("description", "")!!, args.strings("tags"))
            ToolResult.text("Saved asset ${args.string("name")} (${box.sizeX}x${box.sizeY}x${box.sizeZ})")
        },
    )

    /** The furniture tools, published while a plugin provides furniture ([Furniture]), under its name. */
    fun furniture(plugin: Foreman, provider: String) = listOf(
        Tool(
            ForemanTool.LIST_FURNITURE,
            "Lists the server's furniture (custom models): id, surfaces (floor/wall/ceiling/hanging), " +
                "rotation steps, footprint size in blocks, notes from the catalog. Use a filter: there are many.",
            schema {
                string("filter", "Only ids or notes containing this text", required = false)
                string("model", "Only the furniture showing this item model (namespace:path), the one spawn_display shows it as first", required = false)
                enum("format", listOf("text", "json"), "text (default), or json for programs: an array of {id, model, surfaces, rotations, " +
                    "footprint: [[x, y, z]], notes?, poses?}", required = false)
                bool("poses", "With format json: each one's display pose, from the corner of its root block, for every rotation step " +
                    "(floor: as placed on a floor; down, north, south, east, west: attached to that face of a block, where it goes): " +
                    "4x4 matrices, column-major, the model's display.fixed transform still to multiply in. For clients previewing placements", required = false)
                bool("audit", "Compare each one's model with its footprint, standing on an open floor facing north: its model's " +
                    "bounds, the floor cells players walk into it without a collision cell (offsets to add to its footprint) " +
                    "and the footprint cells its model doesn't fill (invisible walls). Use it to fix or review definitions; " +
                    "narrow it with filter (default false)", required = false)
            },
            provider = provider,
        ) { args -> listFurniture(plugin, args) },

        Tool(
            ForemanTool.PLACE_FURNITURE,
            "Places furniture. Floor furniture: {id, pos: the block it stands in (above the floor), or [x, z] " +
                "to stand on the top block of that column (outdoors), and where its front looks: toward: a point [x, z] " +
                "its front looks at (a chair toward its table, a stall toward the street: best when placing next to " +
                "something), or facing: the side (north/south/east/west, or a diagonal like northeast for 8-step " +
                "furniture: a sofa against a north wall faces south) or degrees clockwise from north}. The front is the " +
                "side players use (doors, a screen, a desk's sitter side) and a seat faces the way its sitter looks, so " +
                "a chair and its desk face each other. yaw is the same bearing (0 = front north, 90 = east: the yaw of a " +
                "player in front looking at it), not where a Minecraft yaw looks (yaw 0 looks south): prefer toward or " +
                "facing. Wall/hanging/ceiling furniture: {id, against: the block " +
                "it attaches to, face: the face of that block (north/south/east/west/up/down), yaw? or facing? where the " +
                "face leaves it free to turn (under a ceiling; else the player's)}, which needs a player online. Or let it find the spot: {id, room: a point [x, y, z] in the room (feet level), or [[x, y, z], " +
                "[x, y, z]] its floor box, facing? (else any side with its back to a wall)}: back against a wall, front " +
                "free, clear of doors, doorways and other furniture. {relocate: [x, y, z]} takes the furniture rooted " +
                "there and moves it to the best spot of its room (fixes furniture blocking a doorway). {turn: [x, y, z], " +
                "toward | facing | yaw, root?} turns the furniture rooted there where it stands, the same furniture kept " +
                "(its state, setup, a pasted copy's tags: fixes one facing the wrong way), its root moved to root when " +
                "given (a two-block piece turned half round keeps its blocks with root on its other end). Each placement " +
                "is then checked: its model sunk into walls, it blocking a door or doorway, its facing among its " +
                "neighbours (check `facing`). Look at the result with " +
                "render view=plan. Undo removes them.",
            schema {
                array("items", SchemaBuilder.type("object"), "Furniture to place: [{id, pos, toward? | facing? | yaw?, state?} | {id, against, face, yaw?} | {turn, toward | facing | yaw, root?}]")
                string("claim", "Only place inside this claim (others are refused unless allow_overlap)", required = false)
                bool("allow_overlap", "Allow placing inside other claims (default false)", required = false)
                string("world", "World name", required = false)
            },
            modifies = true,
            provider = provider,
        ) { args -> placeFurniture(plugin, args) },

        Tool(
            ForemanTool.REMOVE_FURNITURE,
            "Removes the furniture whose root block is in a box (no drops). Undo puts it back.",
            schema {
                vec("from", "A corner")
                vec("to", "The opposite corner")
                string("id", "Only this furniture id", required = false)
                string("world", "World name", required = false)
            },
            modifies = true,
            provider = provider,
        ) { args -> removeFurniture(plugin, args) },
    )

    fun saveBox(plugin: Foreman, world: org.bukkit.World, box: Box, name: String, description: String, tags: List<String>) {
        val clipboard = Sync.main {
            WorldEdit.getInstance().newEditSessionBuilder().world(BukkitAdapter.adapt(world)).build().use { session ->
                val region = CuboidRegion(session.world, box.min, box.max)
                val clipboard = BlockArrayClipboard(region)
                clipboard.origin = box.min
                val copy = ForwardExtentCopy(session, region, clipboard, region.minimumPoint)
                copy.isCopyingEntities = true
                Operations.complete(copy)
                clipboard
            }
        }
        plugin.assets.save(name, clipboard, description, tags)
    }

    private fun listAssets(plugin: Foreman, args: Args): ToolResult {
        val filter = args.string("filter", null)?.lowercase()
        val category = args.string("category", null)
        val json = when (args.string("format", "text")) {
            "text" -> false
            "json" -> true
            else -> throw ToolError("format is text or json")
        }
        fun matches(name: String, cat: String?, description: String, tags: List<String>, blocks: List<String>) = (category == null || cat == category) &&
            (filter == null || name.lowercase().contains(filter) || description.lowercase().contains(filter) || tags.any { it.contains(filter) } || blocks.any { it.contains(filter) })
        val files = plugin.assets.list().filter { matches(it.name, it.category, it.description, it.tags, it.blocks) }
        val areas = AreaAssets.info(plugin, AreaAssets.all(plugin.worlds)).filter { matches(it.id, it.category, it.area.note, it.tags, it.blocks) }
        val packed = AssetFileTools.summaries(plugin).filter { matches(it.path + " " + it.content.id, null, it.content.note, it.content.tags, emptyList()) }
        if (json) return ToolResult.text(GsonBuilder().disableHtmlEscaping().create().toJson(JsonArray().apply {
            files.forEach { add(json(it)) }
            areas.forEach { add(json(it)) }
            packed.forEach { add(AssetFileTools.json(it)) }
        }))
        val unindexed = files.count { it.category == null }
        val lines = files.map { a ->
            a.name + (a.category?.let { " ($it)" } ?: "") + (a.size?.let { " ${it[0]}x${it[1]}x${it[2]}" } ?: "") +
                (if (a.blocks.isNotEmpty()) " {${a.blocks.take(4).joinToString(", ")}}" else "") +
                (if (a.tags.isNotEmpty()) " [${a.tags.joinToString(", ")}]" else "") +
                (if (a.description.isNotEmpty()) " — ${a.description}" else "")
        } + areas.map { a ->
            a.id + (a.category?.let { " ($it)" } ?: "") + " ${a.size[0]}x${a.size[1]}x${a.size[2]}" + (if (a.parts > 1) " in ${a.parts} parts" else "") +
                (a.area.anchor?.let { " anchored at ${Box.fmt(it)} (${Box.fmt(a.origin)} from its min corner)" } ?: "") +
                (if (a.blocks.isNotEmpty()) " {${a.blocks.take(4).joinToString(", ")}}" else "") +
                (if (a.tags.isNotEmpty()) " [${a.tags.joinToString(", ")}]" else "") +
                listOfNotNull(a.furniture.takeIf { it > 0 }?.let { "$it furniture" }, a.displays.takeIf { it > 0 }?.let { "$it displays" }).let { if (it.isEmpty()) "" else " " + it.joinToString(", ") } +
                (if (a.area.note.isNotEmpty()) " — ${a.area.note}" else "")
        } + packed.map(AssetFileTools::line)
        return ToolResult.text(
            if (lines.isEmpty()) "No assets" + (if (filter != null || category != null) " matching" else "") + ". Players add some with /foreman asset save, " +
                "by tagging an area `asset` (set_mark tags, /foreman tag), or put .schem files in WorldEdit's schematics folder."
            else lines.take(400).joinToString("\n") + (if (lines.size > 400) "\n… ${lines.size - 400} more: use a filter" else "") +
                (if (unindexed > 0) "\n$unindexed not indexed yet: run index_assets" else "")
        )
    }

    private fun json(a: Assets.Asset) = JsonObject().apply {
        addProperty("id", a.name)
        addProperty("source", "file")
        a.size?.let { s -> add("size", JsonArray().apply { s.forEach { add(it) } }) }
        add("tags", JsonArray().apply { a.tags.forEach { add(it) } })
        addProperty("description", a.description)
        a.category?.let { addProperty("category", it) }
        add("blocks", JsonArray().apply { a.blocks.forEach { add(it) } })
    }

    private fun json(a: AreaAssets.Info) = JsonObject().apply {
        addProperty("id", a.id)
        addProperty("source", "area")
        addProperty("world", a.area.world)
        add("size", JsonArray().apply { a.size.forEach { add(it) } })
        addProperty("parts", a.parts)
        add("origin", JsonArray().apply { add(a.origin.x()); add(a.origin.y()); add(a.origin.z()) })
        a.area.anchor?.let { v -> add("anchor", JsonArray().apply { add(v.x()); add(v.y()); add(v.z()) }) }
        add("tags", JsonArray().apply { a.tags.forEach { add(it) } })
        addProperty("description", a.area.note)
        a.category?.let { addProperty("category", it) }
        add("blocks", JsonArray().apply { a.blocks.forEach { add(it) } })
        addProperty("furniture", a.furniture)
        addProperty("displays", a.displays)
    }

    /** What preview_asset renders: a stage, the box to frame, the caption. */
    private data class Shot(val stage: Camera.Stage, val lo: Vector3d, val hi: Vector3d, val caption: String)

    /** Renders of the last minute by asset, views and size: clients ask for the thumbnails of many assets at once. */
    private val previews = LinkedHashMap<String, Pair<Long, ToolResult>>()

    private fun preview(plugin: Foreman, args: Args): ToolResult {
        val name = args.string("name")
        val views = if (args.has("views")) args.int("views").also { if (it !in 1..16) throw ToolError("views is 1 to 16") } else null
        val size = if (views != null) args.int("size", 256).coerceIn(32, 512) else 0
        val key = "$name|$views|$size"
        val now = System.currentTimeMillis()
        synchronized(previews) {
            previews.values.removeIf { now - it.first > 60_000 }
            previews[key]?.let { return it.second }
        }
        val shot = if (AreaAssets.isId(name)) {
            val area = AreaAssets.get(plugin.worlds, name)
            val scene = AreaAssets.scene(area)
            val b = area.bounds
            Shot(scene.stage, scene.lo, scene.hi, "${AreaAssets.id(area)}: ${b.sizeX}x${b.sizeY}x${b.sizeZ}" + (if (area.boxes.size > 1) " in ${area.boxes.size} parts" else "") +
                ", ${scene.blocks} blocks, ${scene.models} display models" +
                (if (area.note.isNotEmpty()) " — ${area.note}" else ""))
        } else {
            val asset = plugin.assets.get(name)
            val clipboard = plugin.assets.read(asset)
            val region = clipboard.region
            if (region.volume > 400_000) throw ToolError("${asset.name} is too big to preview (${region.volume} blocks)")
            val min = region.minimumPoint
            val cells = HashMap<Triple<Int, Int, Int>, org.bukkit.block.data.BlockData>()
            for (p in region) {
                val data = BukkitAdapter.adapt(clipboard.getBlock(p))
                if (!data.material.isAir) cells[Triple(p.x() - min.x(), p.y() - min.y(), p.z() - min.z())] = data
            }
            if (cells.isEmpty()) throw ToolError("${asset.name} is empty")
            val d = clipboard.dimensions
            Shot(Camera.blocks(cells), Vector3d(0.0), Vector3d(d.x().toDouble(), d.y().toDouble(), d.z().toDouble()),
                "${asset.name}: ${d.x()}x${d.y()}x${d.z()}, ${cells.size} blocks" + (asset.category?.let { ", $it" } ?: "") +
                    (if (asset.description.isNotEmpty()) " — ${asset.description}" else ""))
        }
        val (stage, lo, hi, caption) = shot
        val result = if (views == null) ToolResult.image(Renderer.png(ModelTools.turntable(stage, lo, hi)), caption)
        else ToolResult.images(
            "$caption. $views view${if (views > 1) "s" else ""}, the first from the front-left (north-west; its north is the front)" +
                (if (views > 1) ", then every ${360 / views}° clockwise seen from above" else ""),
            ModelTools.around(stage, lo, hi, views, size).map { Renderer.png(it) },
        )
        synchronized(previews) {
            previews[key] = now to result
            while (previews.size > 256) previews.remove(previews.keys.first())
        }
        return result
    }

    private fun rotation(args: Args): Int {
        val rotate = Math.floorMod(args.int("rotate", 0), 360)
        if (rotate % 90 != 0) throw ToolError("rotate must be 0, 90, 180 or 270")
        return rotate
    }

    private fun pasteArea(plugin: Foreman, args: Args): ToolResult {
        val area = AreaAssets.get(plugin.worlds, args.string("name"))
        return pasteCopy(plugin, args, AreaAssets.id(area), area.name, area.bounds, area.boxes, AreaAssets.origin(area), { world, result -> AreaAssets.prepare(area, world, result) }) { AreaAssets.copy(area) }
    }

    /** paste_asset of a clipboard ([Clipboards]): as it was copied, a detached copy of its own each time. */
    private fun pasteClipboard(plugin: Foreman, args: Args): ToolResult {
        val clip = Clipboards.get(args.string("name"))
        return pasteCopy(plugin, args, Clipboards.ASSET, Clipboards.ASSET, clip.box, listOf(clip.box), clip.copy.origin, { world, result -> Chunks.loadEntities(world, listOf(result)) }) { clip.copy }
    }

    /**
     * Pastes what [read] reads ([box] and its [parts], its [origin] going to the position, named [id], its copies named
     * after [name]) as the args say, [prepare] loading its chunks and those of where it goes off the main thread first.
     */
    private fun pasteCopy(
        plugin: Foreman, args: Args, id: String, name: String, box: Box, parts: List<Box>, origin: BlockVector3,
        prepare: (org.bukkit.World, Box) -> Unit, read: () -> AreaAssets.Copy,
    ): ToolResult {
        val world = plugin.world(args.string("world", null))
        val position = args.vec("position")
        val rotate = rotation(args)
        val mirror = args.bool("mirror", false)
        val placement = Placement(origin, rotate, position, mirror)
        val result = placement.box(box.requireVolume(plugin.limits.maxEditBlocks.toLong(), "paste_asset"))
        val placed = parts.map(placement::box)

        placed.forEach { QualityTools.guard(plugin, world, it, args.string("claim", null), args.bool("allow_overlap", false)) }
        prepare(world, result)
        val label = "paste $id at ${Box.fmt(position)}" + (if (mirror) " mirrored" else "") + if (rotate != 0) " rotated $rotate°" else ""
        val copy = Sync.main { read() }
        val instance = plugin.worlds.instanceId(world.name, name)
        val (pasted, change) = Edits.scoped(world, label) { scope -> AreaAssets.paste(scope, copy, position, rotate, mirror, args.bool("ignore_air", true), instance) }
        args.string("claim", null)?.let { claim -> placed.forEach { plugin.worlds.reserve(claim, world.name, it) } }
        if (json(args)) return ToolResult.text(LibraryTools.json(pasted.instance).apply {
            addProperty("blocks", change.blocks)
            addProperty("displays", pasted.displays)
            addProperty("furniture", pasted.furniture + pasted.replaced)
            addProperty("furniture_lost", pasted.lost)
            addProperty("block_data", pasted.blockData)
            add("children", JsonArray().apply { pasted.children.forEach { add(it.id) } })
        }.toString())
        val copied = listOfNotNull(
            pasted.displays.takeIf { it > 0 }?.let { "$it entities (displays, markers, item frames…)" },
            (pasted.furniture + pasted.replaced).takeIf { it > 0 }?.let { "$it furniture" + if (pasted.replaced > 0) " (${pasted.replaced} placed again: the provider didn't take the copies in)" else "" },
            pasted.lost.takeIf { it > 0 }?.let { "$it furniture that could not be placed (obstructed)" },
            pasted.blockData.takeIf { it > 0 }?.let { "$it block data entries" },
            pasted.instance.points.size.takeIf { it > 0 }?.let { "$it points" },
            pasted.instance.areas.size.takeIf { it > 0 }?.let { "$it areas (${pasted.instance.areas.joinToString(", ")})" },
            pasted.children.size.takeIf { it > 0 }?.let { "$it nested copies (${pasted.children.joinToString(", ") { c -> "${c.id} of ${c.asset}" }})" },
        )
        return InspectTools.result(
            plugin, world, "Pasted $id as instance ${pasted.instance.id}: it occupies ${result.describe()}" +
                (if (placed.size > 1) " in ${placed.size} parts (${placed.joinToString(", ") { it.describe() }}; nothing written between them)" else "") +
                ", ${change.blocks} blocks" + copied.joinToString("") { ", $it" } + ".",
            result, args, id,
        )
    }

    private fun json(args: Args) = when (args.string("format", "text")) {
        "text" -> false
        "json" -> true
        else -> throw ToolError("format is text or json")
    }

    private fun paste(plugin: Foreman, args: Args): ToolResult {
        if (Clipboards.isId(args.string("name"))) return pasteClipboard(plugin, args)
        if (AreaAssets.isId(args.string("name"))) return pasteArea(plugin, args)
        val world = plugin.world(args.string("world", null))
        val asset = plugin.assets.get(args.string("name"))
        val position = args.vec("position")
        val rotate = rotation(args)
        val mirror = args.bool("mirror", false)

        val clipboard = plugin.assets.read(asset)
        val result = footprint(clipboard, rotate, position, mirror)

        QualityTools.guard(plugin, world, result, args.string("claim", null), args.bool("allow_overlap", false))
        val label = "paste ${asset.name} at ${Box.fmt(position)}" + (if (mirror) " mirrored" else "") + if (rotate != 0) " rotated $rotate°" else ""
        Chunks.loadEntities(world, listOf(result))
        val id = plugin.worlds.instanceId(world.name, asset.name)
        val (instance, change) = Edits.scoped(world, label) { scope ->
            pasteSchematic(plugin, scope, asset.name, clipboard, position, rotate, mirror, args.bool("ignore_air", true), id)
        }
        args.string("claim", null)?.let { plugin.worlds.reserve(it, world.name, result) }
        if (json(args)) return ToolResult.text(LibraryTools.json(instance).apply { addProperty("blocks", change.blocks) }.toString())
        return InspectTools.result(plugin, world, "Pasted ${asset.name} as instance ${instance.id}: it occupies ${result.describe()}, ${change.blocks} blocks.", result, args, asset.name)
    }

    /**
     * Pastes schematic [name] ([clipboard]) into the scope's world, its bottom centre at [position], mirrored when
     * [mirror] then turned [rotate]°, as instance [id]: the entities it adds are tagged with it, the blocks it writes
     * recorded (its air too, unless [ignoreAir]), its fingerprint taken. Recorded in the scope's change. Main thread, the
     * chunks of where it goes loaded with their entities.
     */
    fun pasteSchematic(
        plugin: Foreman, scope: EditScope, name: String, clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard,
        position: BlockVector3, rotate: Int, mirror: Boolean, ignoreAir: Boolean, id: String,
    ): Instance {
        val world = scope.world
        // Bottom-center origin, so position and rotation are about the footprint's center.
        clipboard.origin = origin(clipboard)
        val placement = Placement(clipboard.origin, rotate, position, mirror)
        val result = footprint(clipboard, rotate, position, mirror)
        // The entities the paste adds are those that weren't there before: they get the instance's tag.
        val before = Library.entities(world, result).map { it.uniqueId }.toSet()
        val holder = ClipboardHolder(clipboard)
        holder.transform = placement.transform
        Operations.complete(holder.createPaste(scope.session).to(position).ignoreAirBlocks(ignoreAir).copyEntities(true).copyBiomes(false).build())
        Carriers.keep(scope.session, holder, position)
        scope.flush()
        val roots = Furniture.inBox(world, result).filter { it.handle != null }.associateBy { it.entity }
        // Parts plugins spawn again on load (hitboxes, seats) aren't the paste's.
        val added = Library.entities(world, result).filter { it.uniqueId !in before && it.isPersistent }
        // Undo removes them by what they are now (put back by an undo, they are other entities than WorldEdit made).
        added.forEach { e ->
            AreaAssets.tag(e, id)
            val handle = roots[e.uniqueId]?.handle
            if (handle != null) scope.change.spawnedFurniture += handle else scope.change.spawnedEntities += e.uniqueId to e.location
        }
        val recorded = Instance(
            id, world.name, name, null, null, position, rotate, result, emptyList(), emptyList(), added.associate { it.uniqueId to it.uniqueId },
            System.currentTimeMillis(), Caller.current()?.name ?: Caller.CONSOLE.name, AreaAssets.written(clipboard, placement, result, air = !ignoreAir),
            mirror = mirror, air = !ignoreAir,
        )
        plugin.worlds.putInstance(recorded)
        scope.change.restores += Runnable { AreaAssets.forget(recorded) }
        val instance = Fingerprints.taken(world, listOf(recorded)).first()
        plugin.worlds.putInstance(instance)
        return instance
    }

    private class Item(val name: String, val weight: Double, val clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard?, val tree: String?) {
        /** Half the footprint's larger side: the radius used for spacing. */
        val radius: Double = clipboard?.dimensions?.let { max(it.x(), it.z()) / 2.0 } ?: 2.5

        /** The bottom layers that are ground saved with the asset (mostly natural ground): sunk into the ground. */
        val base: Int = clipboard?.let { c ->
            val r = c.region
            var n = 0
            for (y in r.minimumPoint.y()..r.maximumPoint.y()) {
                var ground = 0
                var total = 0
                for (x in r.minimumPoint.x()..r.maximumPoint.x()) for (z in r.minimumPoint.z()..r.maximumPoint.z()) {
                    val m = BukkitAdapter.adapt(c.getBlock(BlockVector3.at(x, y, z)).blockType)
                    if (m.isAir) continue
                    total++
                    if (Blocks.isNaturalGround(m)) ground++
                }
                if (total == 0 || ground < total * 0.8) break
                n++
            }
            n
        } ?: 0
    }

    private fun scatter(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val area = Box.of(args.vec("from"), args.vec("to"))
        val items = args.strings("items").flatMap { spec ->
            val name = spec.substringBefore('*')
            val weight = spec.substringAfter('*', "1").toDoubleOrNull() ?: throw ToolError("Bad weight in '$spec'")
            when {
                name.startsWith("tree:") -> {
                    val kind = name.removePrefix("tree:")
                    if (kind !in TallTrees.KINDS) throw ToolError("Tall trees: ${TallTrees.KINDS.joinToString(", ")}")
                    listOf(Item(name, weight, null, kind))
                }
                name.startsWith("category:") -> {
                    val list = plugin.assets.list().filter { it.category == name.removePrefix("category:") }
                    if (list.isEmpty()) throw ToolError("No asset in $name (run index_assets?)")
                    list.map { Item(it.name, weight / list.size, plugin.assets.read(it), null) }
                }
                else -> listOf(plugin.assets.get(name).let { Item(it.name, weight, plugin.assets.read(it), null) })
            }
        }
        if (items.isEmpty()) throw ToolError("Give items")
        val sizeX = area.max.x() - area.min.x() + 1
        val sizeZ = area.max.z() - area.min.z() + 1
        if (sizeX.toLong() * sizeZ > 512L * 512) throw ToolError("The area is too big: 512x512 at most")
        val target = if (args.has("count")) args.int("count") else (sizeX * sizeZ * args.double("density", 1.0) / 100).toInt().coerceAtLeast(1)
        val spacing = args.double("spacing", 2.0)
        val maxStep = args.int("max_step", 2)
        val sink = args.int("sink", 0)
        val avoid = Blocks.matcher(args.string("avoid", "dirt_path,gravel,coarse_dirt,*_slab,*_stairs")!!)
        val keepClear = if (args.has("keep_clear")) args.array("keep_clear").map { b -> b.asJsonArray.let { Box.of(Args.vecOf(it[0]), Args.vecOf(it[1])) } } else emptyList()
        val rng = kotlin.random.Random(args.int("seed", area.min.x() * 31 + area.min.z()))

        // The ground of every column: its height, or null where nothing may stand.
        val ground = Sync.main {
            Chunks.keepLoaded(world, area)
            Array(sizeX) { i -> Array(sizeZ) { k ->
                val s = Blocks.surface(world, area.min.x() + i, area.min.z() + k)
                s.y.takeIf { s.natural && !s.underLiquid && !avoid(s.material) }
            } }
        }
        fun height(x: Int, z: Int) = ground.getOrNull(x - area.min.x())?.getOrNull(z - area.min.z())

        class Placed(val x: Int, val z: Int, val radius: Double)
        val placed = ArrayList<Placed>()
        val plan = ArrayList<Triple<Item, BlockVector3, Int>>()
        val total = items.sumOf { it.weight }
        var tries = 0
        while (plan.size < target && tries++ < target * 40) {
            var r = rng.nextDouble() * total
            val item = items.firstOrNull { r -= it.weight; r <= 0 } ?: items.last()
            val x = area.min.x() + rng.nextInt(sizeX)
            val z = area.min.z() + rng.nextInt(sizeZ)
            if (placed.any { p -> hypot((p.x - x).toDouble(), (p.z - z).toDouble()) < p.radius + item.radius + spacing }) continue
            val rotate = rng.nextInt(4) * 90
            // The columns its bottom layer stands on (rotated), or the trunk for a tree.
            val feet = item.clipboard?.let { bottom(it, rotate, item.base) } ?: listOf(0 to 0)
            val heights = feet.map { (dx, dz) -> height(x + dx, z + dz) ?: -1 }
            if (heights.any { it < 0 }) continue
            if (heights.max() - heights.min() > maxStep) continue
            val position = BlockVector3.at(x, heights.min() + 1 - sink - item.base, z)
            val box = item.clipboard?.let { footprint(it, rotate, position) } ?: Box(position.subtract(4, 0, 4), position.add(4, 17, 4))
            if (keepClear.any { it.intersect(box) != null }) continue
            if (plugin.worlds.conflicts(world.name, box, null).isNotEmpty()) continue
            placed += Placed(x, z, item.radius)
            plan += Triple(item, position, rotate)
        }
        if (plan.isEmpty()) throw ToolError("Nowhere to put them: no natural, flat enough ground clear of claims, roads and water in ${area.describe()}")

        val label = "scatter ${plan.size} ${items.joinToString(", ") { it.name }.take(80)}"
        val (_, change) = Edits.edit(world, label) { session, _ ->
            for ((item, position, rotate) in plan) {
                if (item.tree != null) {
                    TallTrees.grow(item.tree, position.x(), position.y(), position.z(), rng) { x, y, z, block ->
                        if (Blocks.isCover(world.getType(x, y, z))) session.setBlock(x, y, z, BukkitAdapter.adapt(Bukkit.createBlockData(block)))
                    }
                    continue
                }
                val clipboard = item.clipboard!!
                clipboard.origin = origin(clipboard)
                val holder = ClipboardHolder(clipboard)
                holder.transform = AffineTransform().rotateY(-rotate.toDouble())
                Operations.complete(holder.createPaste(session).to(position).ignoreAirBlocks(true).copyEntities(true).copyBiomes(false).build())
                Carriers.keep(session, holder, position)
            }
        }
        val box = plan.map { (item, p, rotate) -> item.clipboard?.let { footprint(it, rotate, p) } ?: Box(p.subtract(4, 0, 4), p.add(4, 17, 4)) }.reduce { a, b -> a.union(b) }
        Sync.main { Furniture.inBox(world, box) }
        val counts = plan.groupingBy { it.first.name }.eachCount().entries.joinToString(", ") { "${it.value} ${it.key}" }
        val short = if (plan.size < target) " (${target - plan.size} found no room)" else ""
        return InspectTools.result(plugin, world, "Scattered ${plan.size}$short: $counts. ${change.blocks} blocks in ${box.describe()}.", box, args, label)
    }

    /** Bottom-center of a clipboard: what paste_asset and scatter_assets position. */
    private fun origin(clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard): BlockVector3 = AreaAssets.origin(region(clipboard))

    private fun region(clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard) = Box(clipboard.region.minimumPoint, clipboard.region.maximumPoint)

    /**
     * The columns (relative to the origin, turned by [rotate]) where the clipboard's lowest layer above its [base]
     * ground layers has blocks.
     */
    private fun bottom(clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard, rotate: Int, base: Int): List<Pair<Int, Int>> {
        val region = clipboard.region
        val origin = origin(clipboard)
        val transform = AffineTransform().rotateY(-rotate.toDouble())
        val y = region.minimumPoint.y() + base
        val cells = (region.minimumPoint.x()..region.maximumPoint.x()).flatMap { x -> (region.minimumPoint.z()..region.maximumPoint.z()).map { z -> BlockVector3.at(x, y, z) } }
            .filter { !clipboard.getBlock(it).blockType.material.isAir }
            .map { transform.apply(it.subtract(origin).toVector3()).toBlockPoint().let { p -> p.x() to p.z() } }
        return cells.ifEmpty { listOf(0 to 0) }
    }

    fun footprint(clipboard: com.sk89q.worldedit.extent.clipboard.Clipboard, rotate: Int, position: BlockVector3, mirror: Boolean = false): Box =
        AreaAssets.footprint(region(clipboard), rotate, position, mirror)

    private fun notes(plugin: Foreman): Map<String, String> {
        val file = File(plugin.dataFolder, "catalog/furniture.yml")
        if (!file.exists()) return emptyMap()
        val yaml = YamlConfiguration.loadConfiguration(file)
        return yaml.getKeys(false).associateWith { yaml.getString(it) ?: "" }
    }

    private fun listFurniture(plugin: Foreman, args: Args): ToolResult {
        val filter = args.string("filter", null)?.lowercase()
        val model = args.string("model", null)
        val notes = notes(plugin)
        val types = Sync.main {
            Furniture.require().types().filter { t ->
                (filter == null || t.id().contains(filter) || notes[t.id()]?.lowercase()?.contains(filter) == true) &&
                    (model == null || runCatching { t.model() }.getOrNull() == model)
            }
        }
        if (args.bool("audit", false)) return ToolResult.text(audit(types))
        if (args.string("format", "text") == "json") {
            val poses = args.bool("poses", false)
            return ToolResult.text(GsonBuilder().disableHtmlEscaping().create().toJson(JsonArray().apply {
                Sync.main { types.map { furnitureJson(it, notes[it.id()], poses) } }.forEach { add(it) }
            }))
        }
        val lines = types.sortedBy { it.id() }
            .map { d ->
                val cells = d.footprint()
                val size = if (cells.isEmpty()) "1x1x1" else {
                    val xs = cells.map { it.blockX }
                    val ys = cells.map { it.blockY }
                    val zs = cells.map { it.blockZ }
                    "${xs.max() - xs.min() + 1}x${ys.max() - ys.min() + 1}x${zs.max() - zs.min() + 1}"
                }
                "${d.id()} ${d.surfaces().joinToString("/")} ${size} ${d.rotations()}-way" + (notes[d.id()]?.let { " — $it" } ?: "")
            }
        return ToolResult.text(
            if (lines.isEmpty()) "No furniture matches" else
                "id surfaces footprint(x*y*z, unrotated) rotations — notes\n" + lines.take(300).joinToString("\n") +
                    if (lines.size > 300) "\n… ${lines.size - 300} more: use a filter" else ""
        )
    }

    /** list_furniture's audit of [types]: each model against its footprint ([ModelChecks.audit]). */
    private fun audit(types: List<FurnitureType>): String {
        if (types.size > 400) throw ToolError("${types.size} furniture match: audit up to 400, narrow it with filter")
        val (floor, other) = Sync.main { types.partition { "floor" in it.surfaces() } }
        val subjects = Sync.main { floor.map { t -> Triple(t.id(), runCatching { t.model() }.getOrNull(), runCatching { t.pose(0f) }.getOrNull() to t.footprint()) } }
        val out = StringBuilder("Models against footprints, standing on an open floor facing north (offsets [x, y, z] from the root block; " +
            "walk-in: floor cells players walk into the model without a cell there, up to how high, each with the part of it the model fills " +
            "(x, z from the cell's corner, y from the floor); empty: cells its model doesn't fill):\n")
        if (other.isNotEmpty()) out.append("Not floor furniture, left out: ${other.joinToString(", ") { it.id() }}\n")
        var fine = 0
        for ((id, model, rest) in subjects.sortedBy { it.first }) {
            val (pose, footprint) = rest
            val item = model?.let { Models.item(it) }
            if (item == null || pose == null) { out.append("$id: model ${model ?: "unknown"} not found in the resource packs\n"); continue }
            val baked = item.baked.transformed(org.joml.Matrix4d(pose).mul(item.fixed))
            if (baked.solids.isEmpty()) { out.append("$id: its model has no elements\n"); continue }
            val a = ModelChecks.audit(baked.solids, footprint)
            if (a.walkIn.isEmpty() && a.empty.isEmpty()) { fine++; continue }
            fun cells(l: List<Triple<Int, Int, Int>>) = l.joinToString(" ") { (x, y, z) -> "[$x, $y, $z]" }
            out.append("$id: model ${Displays.describe(baked.min, baked.max)}, footprint ${cells(footprint.map { Triple(it.blockX, it.blockY, it.blockZ) }).ifEmpty { "none" }}")
            if (a.walkIn.isNotEmpty()) out.append("; walk-in (up to ${"%.1f".format(a.reach)}): ${a.fill.joinToString(", ")}")
            if (a.empty.isNotEmpty()) out.append("; empty ${cells(a.empty)}")
            out.append("\n")
        }
        out.append(if (fine == subjects.size) "All ${subjects.size} fit their footprints." else "$fine more fit their footprints.")
        return out.toString()
    }

    /** [t] for list_furniture's json, with its [poses] when asked. Main thread. */
    private fun furnitureJson(t: FurnitureType, notes: String?, poses: Boolean) = JsonObject().apply {
        addProperty("id", t.id())
        runCatching { t.model() }.getOrNull()?.let { addProperty("model", it) }
        add("surfaces", JsonArray().apply { t.surfaces().forEach { add(it) } })
        addProperty("rotations", t.rotations())
        add("footprint", JsonArray().apply { t.footprint().forEach { c -> add(JsonArray().apply { add(c.blockX); add(c.blockY); add(c.blockZ) }) } })
        notes?.let { addProperty("notes", it) }
        if (!poses) return@apply
        val yaws = (0 until t.rotations()).map { it * 360f / t.rotations() }
        add("poses", JsonObject().apply {
            add("floor", JsonArray().apply { yaws.forEach { add(matrix(t.pose(it))) } })
            for (face in POSE_FACES) {
                val each = yaws.map { runCatching { t.pose(face, it) }.getOrNull() }
                if (each.all { it != null }) add(face.name.lowercase(), JsonArray().apply { each.forEach { add(matrix(it!!)) } })
            }
        })
    }

    /** The faces furniture attaches to besides floors, for list_furniture's poses. */
    private val POSE_FACES = listOf(BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)

    /** [m] column-major, rounded. */
    private fun matrix(m: org.joml.Matrix4d) = JsonArray().apply { m.get(DoubleArray(16)).forEach { add(Math.round(it * 1e5) / 1e5) } }

    private fun placeFurniture(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val items = args.array("items").map { Args(it.asJsonObject) }

        val change = Change("place ${items.size} furniture", world)
        var turned = 0
        // Furniture already there (for collisions, relocations, turns) must be loaded first.
        items.mapNotNull { i -> listOf("relocate", "turn", "room", "pos").firstOrNull { i.has(it) }?.let { k -> runCatching { i.array(k) }.getOrNull() } }
            .mapNotNull { a -> runCatching { if (a.size() == 2 && a[0].isJsonArray) Args.vecOf(a[0]) else if (a.size() == 3) Args.vecOf(a) else null }.getOrNull() }
            .forEach { p -> Furniture.ensureLoaded(world, Box(p.subtract(16, 4, 16), p.add(16, 6, 16))) }
        // Recorded whatever happens: an item that throws (an unknown id, nothing rooted where turn points) must
        // not leave what the items before it placed or turned out of every history, where no undo reaches it.
        val lines = try {
            Sync.main {
                val provider = Furniture.require()
                items.map { item ->
                    if (item.has("turn")) return@map turn(world, item, change) { turned++ }
                    if (item.has("room") || item.has("relocate")) return@map arrange(plugin, world, item, args, change)
                    val pos = if (item.has("pos")) position(world, item) else null
                    (pos ?: item.vec("against", null))?.let { Chunks.keepLoaded(world, Box(it, it)) }
                    val id = item.string("id")
                    val type = Furniture.type(id)
                    val placed = if (item.has("against")) {
                        // The player calling, else anyone in that world.
                        val player = args.caller?.let { Bukkit.getPlayer(it.id) }?.takeIf { it.world == world } ?: Bukkit.getOnlinePlayers().firstOrNull { it.world == world }
                            ?: throw ToolError("Wall/ceiling placement needs a player online in ${world.name}")
                        val against = item.vec("against")
                        val face = runCatching { BlockFace.valueOf(item.string("face").uppercase()) }.getOrNull()
                            ?: throw ToolError("face must be north, south, east, west, up or down")
                        val block = world.getBlockAt(against.x(), against.y(), against.z())
                        (if (item.has("yaw") || item.has("facing") || item.has("toward")) provider.place(type, player, block, face, yaw(item, against)) else provider.place(type, player, block, face))
                            ?.also { change.spawnedFurniture += it.handle }?.let(Furniture::of)?.also { change.touch(BlockVector3.at(it.x, it.y, it.z).let { p -> Box(p, p) }) }
                    } else {
                        pos ?: throw ToolError("Floor furniture needs pos")
                        QualityTools.guard(plugin, world, Box(pos, pos), args.string("claim", null), args.bool("allow_overlap", false))
                        Furniture.spawn(world, type, pos, yaw(item, pos), item.string("state", null), change)
                    }
                    val wanted = if (item.has("against") && !item.has("yaw") && !item.has("facing") && !item.has("toward")) null else yaw(item, pos)
                    placed?.let { "$id placed at [${it.x}, ${it.y}, ${it.z}] facing ${Checks.front(it.yaw).name.lowercase()}" +
                        (wanted?.let { w -> snapNote(item, type, w, it.yaw) } ?: "") + inspect(world, it) }
                        ?: "$id: placement refused (obstructed or protected)"
                }
            }
        } finally {
            change.blocks = change.spawnedFurniture.size + change.removedFurniture.size + turned
            if (change.blocks > 0) Edits.record(change)
        }
        return ToolResult.text(lines.joinToString("\n"))
    }

    /**
     * place_furniture with `turn`: the furniture rooted there turned to face where `facing`, `toward` or `yaw` says,
     * its root moved to `root` when given (a two-block piece turned half round keeps its cells with its root on its other
     * end), the same furniture kept. [turned] is run once it is, so the change counts it and undo takes it back. Main
     * thread.
     */
    private fun turn(world: org.bukkit.World, item: Args, change: Change, turned: () -> Unit): String {
        val at = item.vec("turn")
        Chunks.keepLoaded(world, Box(at, at))
        val f = Furniture.inBox(world, Box(at, at)).firstOrNull() ?: throw ToolError("No furniture rooted at ${Box.fmt(at)}")
        if (!item.has("facing") && !item.has("toward") && !item.has("yaw")) throw ToolError("turn needs facing, toward or yaw")
        val root = item.vec("root", null) ?: at
        val wanted = yaw(item, root)
        val placed = try {
            Furniture.turn(world, f, root, wanted, change) ?: throw ToolError("This server's furniture doesn't turn in place: remove and place it again")
        } catch (e: IllegalStateException) {
            return "${f.id} at ${Box.fmt(at)}: not turned: ${e.message}"
        }
        turned()
        val type = Furniture.type(f.id)
        return "${f.id} turned at [${placed.x}, ${placed.y}, ${placed.z}] facing ${Checks.front(placed.yaw).name.lowercase()}" +
            snapNote(item, type, wanted, placed.yaw) + inspect(world, placed)
    }

    /** place_furniture with `room` or `relocate`: the best spot of the room (see [Arrange]). Main thread. */
    private fun arrange(plugin: Foreman, world: org.bukkit.World, item: Args, args: Args, change: Change): String {
        var id = item.string("id", null)
        var state = item.string("state", null)
        var original: Furniture.Placed? = null
        val roomArg = if (item.has("room")) item.array("room") else null
        val point: BlockVector3
        var box: Box? = null
        if (item.has("relocate")) {
            point = item.vec("relocate")
            Chunks.keepLoaded(world, Box(point, point))
            val f = Furniture.inBox(world, Box(point, point)).firstOrNull() ?: throw ToolError("No furniture rooted at ${Box.fmt(point)}")
            id = f.id
            state = f.state
            original = f
            Furniture.lift(world, listOf(f), change)
        } else if (roomArg != null && roomArg.size() == 2 && roomArg[0].isJsonArray) {
            box = Box.of(Args.vecOf(roomArg[0]), Args.vecOf(roomArg[1]))
            point = box.min
        } else {
            point = item.vec("room")
        }
        val type = Furniture.type(id ?: throw ToolError("Give id"))
        val y = box?.min?.y() ?: point.y()
        val area = (box ?: Box(point, point)).let { b -> Box(BlockVector3.at(b.min.x() - 14, y - 2, b.min.z() - 14), BlockVector3.at(b.max.x() + 14, y + 5, b.max.z() + 14)) }
        val grid = Grid.read(world, area)
        val walk = Walk(grid)
        val openings = Checks.openings(grid, walk)
        val room = if (box != null) (box.min.x()..box.max.x()).flatMap { x -> (box.min.z()..box.max.z()).map { z -> BlockVector3.at(x, y, z) } }
            .filter { c -> walk.column(c.x(), c.z()).any { walk.nodes[it].y == y } }.toSet()
        else Arrange.room(grid, walk, openings, point)
        val taken = Furniture.inBox(world, area).flatMap { f -> f.cells.ifEmpty { listOf(BlockVector3.at(f.x, f.y, f.z)) } }.toSet()
        val facing = item.string("facing", null)?.let { runCatching { BlockFace.valueOf(it.uppercase()) }.getOrNull() ?: throw ToolError("facing must be north, south, east or west") }
        val why = HashMap<String, Int>()
        val spot = Arrange.find(grid, room, openings, type.footprint(), taken, facing, ModelTools.boundsByFacing(type), why)
        if (spot == null) {
            // Nothing fits: a relocated furniture goes back where it was.
            original?.let { Furniture.spawn(world, type, BlockVector3.at(it.x, it.y, it.z), it.yaw, it.state, change) }
            return "$id: no free spot against a wall in that room (${room.size} floor cells; refused: " +
                why.entries.sortedByDescending { it.value }.joinToString(", ") { if (it.value == 0) it.key else "${it.key} ${it.value}" } + ")" +
                if (original != null) ", left where it was" else ""
        }
        QualityTools.guard(plugin, world, Box(spot.root, spot.root), args.string("claim", null), args.bool("allow_overlap", true))
        val placed = Furniture.spawn(world, type, spot.root, spot.yaw, state, change)
        return placed?.let { "$id ${if (original != null) "moved" else "placed"} to ${Box.fmt(spot.root)} facing ${spot.facing.name.lowercase()}" + inspect(world, it) }
            ?: "$id: placement refused at ${Box.fmt(spot.root)}"
    }

    /**
     * The bearing a piece's front looks to, in degrees clockwise from north (0 north, 90 east), which is the yaw of a
     * player standing in front of it looking at it: from `toward` (a point the front looks at, from the block at [at]),
     * `facing` (a side, a diagonal or degrees) or `yaw`.
     */
    private fun yaw(item: Args, at: BlockVector3? = null): Float {
        if (item.has("toward")) {
            val t = item.array("toward")
            if (t.size() !in 2..3) throw ToolError("toward is [x, z] or [x, y, z]")
            val from = at ?: item.vec("against", null) ?: throw ToolError("toward needs pos")
            val dx = t[0].asDouble - (from.x() + 0.5)
            val dz = t[t.size() - 1].asDouble - (from.z() + 0.5)
            if (dx * dx + dz * dz < 1e-6) throw ToolError("toward is the furniture's own block")
            return Math.toDegrees(kotlin.math.atan2(dx, -dz)).toFloat()
        }
        val facing = item.string("facing", null) ?: return item.double("yaw", 0.0).toFloat()
        facing.toDoubleOrNull()?.let { return it.toFloat() }
        return when (facing.lowercase().replace("_", "").replace("-", "")) {
            "north" -> 0f; "northeast" -> 45f; "east" -> 90f; "southeast" -> 135f
            "south" -> 180f; "southwest" -> 225f; "west" -> 270f; "northwest" -> 315f
            else -> throw ToolError("facing is a side (north, east, south, west, or a diagonal like northeast) or degrees clockwise from north")
        }
    }

    /** What `toward` or a `facing` between [type]'s rotation steps gave: where it really faces, when that's well off. */
    private fun snapNote(item: Args, type: games.qore.foreman.server.api.FurnitureType, wanted: Float, placed: Float): String {
        if (!item.has("toward") && item.string("facing", null)?.let { it.lowercase() in setOf("north", "east", "south", "west") } != false) return ""
        val off = Math.abs(Placement.normalize(wanted - placed))
        return if (off < 20f) "" else " (wanted ${Math.round(Placement.normalize(wanted) + 360) % 360}°: it turns in ${type.rotations()} steps)"
    }

    /** Problems of a furniture just placed: its model inside blocks, a door or doorway it blocks. Main thread. */
    private fun inspect(world: org.bukkit.World, f: Furniture.Placed): String {
        val box = Box(BlockVector3.at(f.x - 4, f.y - 2, f.z - 4), BlockVector3.at(f.x + 4, f.y + 4, f.z + 4))
        val grid = Grid.read(world, box)
        val all = Displays.bake(Displays.read(world, box))
        val shown = all.filter { it.id == f.entity }
        val report = Checks.run(grid, listOf(f), shown, setOf("furniture", "doors", "collision"), Checks.Options())
        // Its facing among its neighbours: a chair turned away from its table, a desk turning its back to the chair
        val near = Furniture.inBox(world, box).filter { it.handle != f.handle } + f
        val root = "[${f.x}, ${f.y}, ${f.z}]"
        val facing = Checks.run(grid, near, all, setOf("facing"), Checks.Options()).issues
            .filter { (it.x == f.x && it.y == f.y && it.z == f.z) || it.text.contains(root) }
        val mine = report.issues.filter { it.check == "furniture" || it.text.contains(f.id) } + facing
        val model = shown.firstOrNull()?.baked?.let { " (model ${Displays.describe(it.min, it.max)})" } ?: ""
        return model + mine.joinToString("") { "\n  ! ${it.text}" }
    }

    /** `pos` as [x, y, z], or [x, z] on the top block of the column. */
    private fun position(world: org.bukkit.World, item: Args): BlockVector3 {
        val a = item.array("pos")
        return when (a.size()) {
            3 -> Args.vecOf(a)
            2 -> BlockVector3.at(a[0].asInt, Blocks.surface(world, a[0].asInt, a[1].asInt).y + 1, a[1].asInt)
            else -> throw ToolError("pos is [x, y, z] or [x, z], got $a")
        }
    }

    /** Removes the furniture rooted in [box] (only [only] if given) into [change], for undo. Main thread, loaded first. */
    fun removeIn(world: org.bukkit.World, box: Box, only: String?, change: Change) {
        Furniture.lift(world, Furniture.inBox(world, box).filter { only == null || it.id == only }, change)
    }

    private fun removeFurniture(plugin: Foreman, args: Args): ToolResult {
        val world = plugin.world(args.string("world", null))
        val box = Box.of(args.vec("from"), args.vec("to"))
        val only = args.string("id", null)
        Locks.guard(world.name, box)

        val change = Change("remove furniture in ${box.describe()}", world)
        Furniture.ensureLoaded(world, box)
        Sync.main { removeIn(world, box, only, change) }
        change.blocks = change.removedFurniture.size
        if (change.removedFurniture.isNotEmpty()) Edits.record(change)
        return ToolResult.text("Removed ${change.removedFurniture.size} furniture" + change.removedFurniture.groupingBy { it.id }.eachCount().entries.joinToString("") { "\n  ${it.value}x ${it.key}" })
    }
}
