package games.qore.foreman.client.flashback

import games.qore.foreman.client.flashback.FlashbackLayer.CameraKey
import games.qore.foreman.client.flashback.FlashbackLayer.Follow
import games.qore.foreman.client.flashback.FlashbackLayer.Replay
import games.qore.foreman.client.mc.Mc
import games.qore.foreman.client.mcp.ClientMcp
import games.qore.foreman.client.mcp.ClientTool
import games.qore.foreman.client.mcp.ClientTools
import games.qore.foreman.client.mcp.ToolFailure
import games.qore.foreman.client.util.JSON
import games.qore.foreman.client.util.arr
import games.qore.foreman.client.util.bool
import games.qore.foreman.client.util.double
import games.qore.foreman.client.util.get
import games.qore.foreman.client.util.int
import games.qore.foreman.client.util.obj
import games.qore.foreman.client.util.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.LevelLoadingScreen
import net.minecraft.resources.Identifier
import net.minecraft.util.FileUtil
import net.minecraft.world.phys.Vec3
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Tools driving Flashback, the replay mod, for cinematic shots of a recorded session: record, list and open replays,
 * seek, set the camera's keyframes, hide what the shot shouldn't show, export a video. Flashback has no API: they work
 * through the version layer ([FlashbackLayer], [Mc.flashback]), compiled against one Flashback release and refusing any
 * other. Without Flashback only flashback_status is listed, to say so. Nothing runs while no tool is called.
 */
object FlashbackTools {
    private const val MOD = "flashback"
    private const val GROUP = "Replay"
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** Ticks a playing replay may be past the tick [seek] asked for and still count as there (2 s of replay). */
    private const val PASSED = 40

    /** The export these tools started last, to say how it ended once Flashback has let it go. */
    @Volatile private var started: Started? = null
    /** The name `flashback_record start` was given, for its stop. */
    @Volatile private var recordingName: String? = null

    private class Started(val output: Path, val frames: Int, val at: Long, val video: Double)

    fun init() {
        ClientMcp.register(ClientTool(
            "flashback_status",
            "Flashback (the replay mod): whether it is installed in a version these tools drive, whether it records, the " +
                "replay open in its editor (time, length, paused, keyframe tracks, export range, the world clocks the client " +
                "has: the day's and those datapack timelines read), the export running " +
                "(frame of frames) or how the last one ended (its file and size), and where replays are saved.",
            schema(),
            acts = { false },
            group = GROUP,
        ) { _, _ -> listOf(ClientMcp.text(status())) })
        if (!FabricLoader.getInstance().isModLoaded(MOD)) return

        ClientMcp.register(ClientTool(
            "flashback_record",
            "Records with Flashback: `start` records what the client receives from here on (the world, entities, the " +
                "player), `stop` saves it as a replay (`name`, else the start's, else the date) in Flashback's replays " +
                "folder and returns its file and length, `cancel` throws it away. Then flashback_open it to film it.",
            schema(
                "action" to prop("string", "start, stop, cancel or status (default)"),
                "name" to prop("string", "the replay's name (also its file name), with start or stop"),
            ),
            enabled = { it.allowCommands },
            acts = { (it["action"].str() ?: "status") != "status" },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(record(args))) })

        ClientMcp.register(ClientTool(
            "flashback_replays",
            "The replays saved in Flashback's replays folder, newest first: name, file, length, when recorded, size, world.",
            schema("limit" to prop("integer", "at most this many (default 20)")),
            acts = { false },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(replays(args["limit"].int() ?: 20))) })

        ClientMcp.register(ClientTool(
            "flashback_open",
            "Opens a replay in Flashback's editor and waits until it is loaded: the player LEAVES the world or server they " +
                "are in (client_connect joins it again after flashback_close). The replay starts paused at its first tick, " +
                "the camera free. Returns its length and keyframe tracks.",
            schema(
                "replay" to prop("string", "its name, its file name (flashback_replays) or a .zip path"),
                "wait_ms" to prop("integer", "how long to wait for it to load (default 60000)"),
            ),
            enabled = { it.allowCommands },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(open(args))) })

        ClientMcp.register(ClientTool(
            "flashback_close",
            "Leaves the replay open in Flashback for the title screen (its keyframes and settings are kept with it). " +
                "client_connect joins a server again.",
            schema(),
            enabled = { it.allowCommands },
            group = GROUP,
        ) { _, _ -> listOf(ClientMcp.text(close())) })

        ClientMcp.register(ClientTool(
            "flashback_seek",
            "Moves the open replay to a time (`at` seconds or `tick`, 20 a second), waits until it is there and applies " +
                "the camera keyframes at that time; `play` plays or pauses it, `speed` sets its playback speed in the " +
                "editor. To see a shot: flashback_seek to its time, then client_screenshot with hide_hud (F1 hides the editor).",
            schema(
                "at" to prop("number", "seconds into the replay"),
                "tick" to prop("integer", "or a replay tick"),
                "play" to prop("boolean", "true plays, false pauses (default: as it was)"),
                "speed" to prop("number", "playback speed in the editor, 1 = real time"),
            ),
            enabled = { it.allowCommands },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(seek(args))) })

        ClientMcp.register(ClientTool(
            "flashback_camera",
            "Sets the open replay's camera: replaces its camera keyframe tracks with `keyframes` (one undo step in " +
                "Flashback). A fixed key is where the eye is (x, y, z) and where it looks (yaw and pitch, or `look_at` a " +
                "point); a following key keeps the camera on an entity (`follow`: its UUID or a player's name), `view_offset` " +
                "[right, up, behind] from where it faces. All keys fixed or all following. The camera moves between keys " +
                "with each key's `easing` (smooth: a spline through them; turns take the short way, so a turn past 180 " +
                "degrees needs a key between). `fov` keys an FOV track. No keyframes and `clear`: removes the camera tracks.",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("keyframes", buildJsonObject {
                        put("type", "array")
                        put("description", "the keys, any order")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("t", prop("number", "seconds into the replay"))
                                put("tick", prop("integer", "or a replay tick"))
                                put("x", prop("number", "the eye's position (fixed key)"))
                                put("y", prop("number", ""))
                                put("z", prop("number", ""))
                                put("yaw", prop("number", "0 = south, 90 = west, -90 = east, 180 = north"))
                                put("pitch", prop("number", "-90 = up, 90 = down"))
                                put("look_at", numberList("[x, y, z]: face this point instead of yaw and pitch"))
                                put("follow", prop("string", "an entity's UUID or a player's name (following key)"))
                                put("part", prop("string", "with follow: head (looks where it looks), body (default) or root"))
                                put("view_offset", numberList("with follow: [right, up, behind] blocks, turned with the entity (default [0, 0, 4])"))
                                put("offset", numberList("with follow: [x, y, z] blocks in the world"))
                                put("yaw_offset", prop("number", "with follow: degrees added to its yaw"))
                                put("pitch_offset", prop("number", "with follow: degrees added to its pitch"))
                                put("roll", prop("number", "degrees"))
                                put("fov", prop("number", "field of view in degrees at this key"))
                                put("easing", prop("string", FlashbackLayer.EASINGS.joinToString() + " (default: `easing`)"))
                            })
                        })
                    })
                    put("easing", prop("string", "the keys' default easing (default smooth)"))
                    put("clear", prop("boolean", "with no keyframes: remove the camera tracks"))
                })
            },
            enabled = { it.allowCommands },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(camera(args))) })

        ClientMcp.register(ClientTool(
            "flashback_visibility",
            "What the open replay shows, in its editor and exports: HUD parts, name tags, kinds of things, and entities " +
                "or entity types hidden (an entity by UUID or a player's name, as client_entities lists them). Without " +
                "arguments, the current settings. Saved with the replay.",
            schema(
                "hud" to prop("boolean", "every HUD part below at once"),
                "chat" to prop("boolean", ""), "boss_bar" to prop("boolean", ""), "titles" to prop("boolean", ""),
                "scoreboard" to prop("boolean", ""), "action_bar" to prop("boolean", ""), "hotbar" to prop("boolean", ""),
                "name_tags" to prop("boolean", "every name tag"),
                "entities" to prop("boolean", "entities other than players"),
                "players" to prop("boolean", ""), "particles" to prop("boolean", ""),
                "sky" to prop("boolean", "false: a flat colour behind the world"),
                "spectators" to prop("boolean", "players in spectator mode"),
                "glow" to prop("boolean", "glowing outlines (false: none, but on entities Flashback's entity menu forces to glow)"),
                "hide" to stringList("entities to hide: UUIDs or player names"),
                "show" to stringList("entities to show again, or [\"all\"]"),
                "hide_name_tags" to stringList("entities whose name tag to hide"),
                "show_name_tags" to stringList("entities whose name tag to show again, or [\"all\"]"),
                "hide_types" to stringList("entity types to hide, e.g. minecraft:item"),
                "show_types" to stringList("entity types to show again, or [\"all\"]"),
            ),
            enabled = { it.allowCommands },
            acts = { it.isNotEmpty() },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(visibility(args))) })

        ClientMcp.register(ClientTool(
            "flashback_effects",
            "The post effects (full-screen shaders: the server's night, fog, lights…) the open replay draws in its editor and " +
                "exports. Flashback records them but doesn't play them back: Foreman does, as the recording client had them " +
                "at each time (replays recorded without Foreman's recorder carry only the changes made while recording). " +
                "`set` replaces them for the whole replay ([] for none), `add` draws more on top of the recorded ones, " +
                "`remove` takes ids out of the hand-set ones, `clear` goes back to the recorded ones alone; saved for the " +
                "replay. Without arguments: what is recorded at this time, set by hand, and drawn. Ids are kept exactly as " +
                "given, a variant's too (`namespace:effect/step`); client_post_effects available lists the declared ones.",
            schema(
                "set" to stringList("post effect ids drawn in place of the recorded ones, for the whole replay"),
                "add" to stringList("post effect ids drawn on top of the recorded ones"),
                "remove" to stringList("ids taken out of the set or added ones"),
                "clear" to prop("boolean", "forget the hand-set ones: the recorded ones alone"),
            ),
            enabled = { it.allowCommands },
            acts = { it.isNotEmpty() },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(effects(args))) })

        ClientMcp.register(ClientTool(
            "flashback_export",
            "Renders the open replay to a video with Flashback, frame by frame (so `speed` below 1 is smooth slow motion), " +
                "through the camera keyframes. Returns at once: the export starts on the next frame and holds the game " +
                "until it ends (other tools wait); flashback_status shows its progress, then the file. Range: `start`/" +
                "`end` (seconds) or `start_tick`/`end_tick`, else the timeline's export range, else the keyframes' span, " +
                "else the whole replay.",
            schema(
                "start" to prop("number", "seconds into the replay"), "end" to prop("number", "seconds"),
                "start_tick" to prop("integer", "or ticks"), "end_tick" to prop("integer", ""),
                "width" to prop("integer", "pixels (default 1920)"), "height" to prop("integer", "pixels (default 1080)"),
                "fps" to prop("number", "frames per second (default 60)"),
                "output" to prop("string", "the file (a folder for png); relative: in <game dir>/flashback/exports (default <replay>-<date>.<container>)"),
                "container" to prop("string", "mp4 (default), mkv, webm, mov, avi, gif, png (a picture per frame)…"),
                "codec" to prop("string", "h264, h265, av1, vp9… (default: the container's first)"),
                "encoder" to prop("string", "an FFmpeg encoder of the codec, e.g. libx264 (default: Flashback's pick)"),
                "bitrate" to prop("string", "e.g. 20m or 8000k (default 20m); 0: the encoder's best"),
                "speed" to prop("number", "replay speed: 0.25 = four times slower, 2 = twice as fast (default: the replay's own speed keyframes)"),
                "audio" to prop("boolean", "record the game's sound (default false)"),
                "hud" to prop("boolean", "draw the HUD (default false: the world alone)"),
                "ssaa" to prop("boolean", "render at twice the size and scale down, smoother edges (default false)"),
            ),
            enabled = { it.allowCommands },
            group = GROUP,
        ) { _, args -> listOf(ClientMcp.text(export(args))) })
    }

    // --- Flashback and its version ---

    private fun installed(): String? = FabricLoader.getInstance().getModContainer(MOD).map { it.metadata.version.friendlyString }.orElse(null)

    /** Why the tools can't drive the Flashback here, or null when they can. */
    private fun unsupported(): String? {
        val installed = installed() ?: return "Flashback isn't installed" + (if (Mc.FLASHBACK.isEmpty()) "" else " (these tools drive Flashback ${Mc.FLASHBACK}, on Modrinth)")
        if (Mc.FLASHBACK.isEmpty()) return "Flashback $installed is installed, but this build of Foreman drives no Flashback on this Minecraft version"
        if (installed != Mc.FLASHBACK) return "Flashback $installed is installed; these tools are made for Flashback ${Mc.FLASHBACK} (they reach into its " +
            "internals, which change between releases): install ${Mc.FLASHBACK}, or a Foreman made for $installed"
        return null
    }

    private fun layer(): FlashbackLayer {
        unsupported()?.let { throw ToolFailure(it) }
        return Mc.flashback()
    }

    /** The layer, refusing while an export holds the game. */
    private fun idle(): FlashbackLayer = layer().also { layer ->
        layer.export()?.let { throw ToolFailure("An export is running (${exportLine(it)}): wait for it, flashback_status shows its progress") }
    }

    // --- flashback_status ---

    private fun status(): String {
        unsupported()?.let { return it }
        val layer = Mc.flashback()
        val export = layer.export()
        // an export holds the client thread: read without it then
        val (recording, replay) = if (export != null) runCatching { layer.recording() to layer.replay() }.getOrElse { null to null }
            else ClientTools.onClient { layer.recording() to layer.replay() }
        val lines = mutableListOf("Flashback ${installed()}; replays saved in ${layer.replayFolder}")
        lines += recording?.let { "Recording" + (it.ticks?.let { t -> ": ${seconds(t)}" } ?: "") + if (it.paused) " (paused)" else "" } ?: "Not recording"
        lines += replay?.let { describe(it) } ?: "No replay open"
        lines += export?.let { "Export: " + exportLine(it) } ?: finished() ?: "No export running"
        return lines.joinToString("\n")
    }

    private fun describe(replay: Replay): String {
        val lines = mutableListOf("Replay \"${replay.name}\"" + (replay.file?.let { " ($it)" } ?: "") +
            ": at ${seconds(replay.tick)} of ${seconds(replay.totalTicks)} (tick ${replay.tick} of ${replay.totalTicks}), " +
            (if (replay.paused) "paused" else "playing") + (if (replay.speed != 1f) ", speed %.2fx".format(Locale.ROOT, replay.speed) else ""))
        lines += if (replay.tracks.isEmpty()) "No keyframe tracks" else "Tracks: " + replay.tracks.joinToString("; ") { t ->
            "${t.type}${if (t.enabled) "" else " (off)"} ${t.ticks.size} keys at ticks ${t.ticks.take(12).joinToString()}${if (t.ticks.size > 12) "…" else ""}"
        }
        if (replay.clocks.isNotEmpty()) lines += "World clocks: " + replay.clocks.joinToString { c -> "${c.id} ${c.ticks}" + if (c.rate == 0f) " (stopped)" else if (c.rate != 1f) " (x${c.rate})" else "" }
        lines += "Export range: " + when {
            replay.exportRange != null -> "ticks ${replay.exportRange.first}-${replay.exportRange.last} (set on the timeline)"
            replay.keyframeSpan != null && replay.keyframeSpan.last > replay.keyframeSpan.first -> "ticks ${replay.keyframeSpan.first}-${replay.keyframeSpan.last} (the keyframes' span)"
            else -> "the whole replay"
        }
        return lines.joinToString("\n")
    }

    private fun exportLine(p: FlashbackLayer.ExportProgress): String {
        val at = if (!p.running) "starting" else if (p.frames <= 0) "warming up" else "frame ${p.frame} of ${p.frames} (${p.frame * 100 / p.frames} %)"
        return "$at, replay ticks ${p.start}-${p.end}, to ${p.output}"
    }

    /** How the export these tools started last ended, once Flashback has let it go. */
    private fun finished(): String? {
        val last = started ?: return null
        val took = (System.currentTimeMillis() - last.at) / 1000
        val output = last.output
        if (output.isDirectory()) {
            val files = output.listDirectoryEntries().size
            return "Last export: $files files in $output (started ${took} s ago)"
        }
        if (!Files.isRegularFile(output)) return "Last export: no file at $output: it failed or was cancelled (client_log says why)"
        return "Last export done: $output, %.1f MB, a %.1f s video of %d frames (started %d s ago)".format(Locale.ROOT, output.fileSize() / 1e6, last.video, last.frames, took)
    }

    // --- flashback_record ---

    private fun record(args: JsonObject): String {
        val layer = layer()
        return when (args["action"].str() ?: "status") {
            "start" -> {
                idle()
                ClientTools.onClient {
                    if (layer.recording() != null) throw ToolFailure("Already recording: stop it first")
                    layer.startRecording()?.let { throw ToolFailure(it) }
                }
                recordingName = args["name"].str()?.takeIf { it.isNotBlank() }
                "Recording" + (recordingName?.let { " \"$it\"" } ?: "") + ": flashback_record stop saves it in ${layer.replayFolder}"
            }
            "stop" -> {
                if (ClientTools.onClient { layer.recording() } == null) throw ToolFailure("Not recording")
                val name = args["name"].str()?.takeIf { it.isNotBlank() } ?: recordingName ?: LocalDateTime.now().format(STAMP)
                val folder = layer.replayFolder
                Files.createDirectories(folder)
                val file = folder.resolve(FileUtil.findAvailableName(folder, name, ".zip"))
                layer.stopRecording(file, name)
                recordingName = null
                if (!Files.isRegularFile(file)) throw ToolFailure("Flashback didn't write $file (client_log says why)")
                val ticks = metadata(file)?.get("total_ticks").int()
                "Saved the replay \"$name\": $file" + (ticks?.let { ", ${seconds(it)}" } ?: "") + "; flashback_open it to film it"
            }
            "cancel" -> {
                ClientTools.onClient { layer.cancelRecording() }
                recordingName = null
                "Recording thrown away"
            }
            "status" -> ClientTools.onClient { layer.recording() }?.let { r -> "Recording" + (r.ticks?.let { ": ${seconds(it)}" } ?: "") + if (r.paused) " (paused)" else "" } ?: "Not recording"
            else -> throw ToolFailure("action: start, stop, cancel or status")
        }
    }

    // --- flashback_replays ---

    private class Saved(val file: Path, val meta: JsonObject?) {
        val name get() = meta?.get("name").str() ?: file.fileName.toString().removeSuffix(".zip")
        val modified get() = file.getLastModifiedTime().toMillis()
    }

    private fun saved(layer: FlashbackLayer): List<Saved> {
        val folder = layer.replayFolder
        if (!Files.isDirectory(folder)) return emptyList()
        return folder.listDirectoryEntries().filter { it.extension == "zip" && Files.isRegularFile(it) }.map { Saved(it, metadata(it)) }.sortedByDescending { it.modified }
    }

    private fun replays(limit: Int): String {
        val layer = layer()
        val all = saved(layer)
        if (all.isEmpty()) return "No replay in ${layer.replayFolder}"
        return "${all.size} replays in ${layer.replayFolder}, newest first:\n" + all.take(limit.coerceIn(1, 500)).joinToString("\n") { s ->
            val ticks = s.meta?.get("total_ticks").int()
            "\"${s.name}\": ${s.file.fileName}" + (ticks?.let { ", ${seconds(it)}" } ?: "") +
                ", recorded ${DATE.format(Instant.ofEpochMilli(s.modified).atZone(ZoneId.systemDefault()))}" +
                ", %.1f MB".format(Locale.ROOT, s.file.fileSize() / 1e6) + (s.meta?.get("world_name").str()?.let { ", world $it" } ?: "")
        }
    }

    /** A replay's metadata.json, or null when it can't be read. */
    private fun metadata(file: Path): JsonObject? = runCatching {
        ZipFile(file.toFile()).use { zip -> zip.getEntry("metadata.json")?.let { zip.getInputStream(it).readBytes().decodeToString() } }
            ?.let { JSON.parseToJsonElement(it).obj() }
    }.getOrNull()

    private fun find(layer: FlashbackLayer, ref: String): Path {
        val path = runCatching { Path.of(ref) }.getOrNull()
        if (path != null && path.isAbsolute) return path.takeIf { Files.isRegularFile(it) } ?: throw ToolFailure("No file $ref")
        val folder = layer.replayFolder
        listOf(ref, "$ref.zip").mapNotNull { runCatching { folder.resolve(it) }.getOrNull() }.firstOrNull { Files.isRegularFile(it) }?.let { return it }
        val all = saved(layer)
        all.firstOrNull { it.name.equals(ref, true) }?.let { return it.file }
        throw ToolFailure("No replay \"$ref\" in $folder" + if (all.isEmpty()) "" else ": " + all.take(20).joinToString { "\"${it.name}\" (${it.file.fileName})" })
    }

    // --- flashback_open, flashback_close, flashback_seek ---

    private fun open(args: JsonObject): String {
        val layer = idle()
        val ref = args["replay"].str()?.takeIf { it.isNotBlank() } ?: throw ToolFailure("Give replay: a name or file from flashback_replays")
        val file = find(layer, ref)
        if (ClientTools.onClient { layer.recording() } != null) throw ToolFailure("Recording: opening a replay leaves the world, flashback_record stop first")
        val wait = (args["wait_ms"].int() ?: 60_000).coerceIn(5_000, 300_000).toLong()
        // not waited for here: it holds the client thread while it loads
        val opening = submit { layer.openReplay(file) }
        waitUntil(wait, opening) { minecraft ->
            minecraft.level != null && minecraft.player != null && minecraft.gui.screen() !is LevelLoadingScreen && layer.replay() != null
        } ?: throw ToolFailure("$file isn't open after ${wait / 1000} s: " + (onClientOrNull { layer.replay() }?.let { "still loading" } ?: "client_log says why"))
        val replay = ClientTools.onClient { layer.replay() } ?: throw ToolFailure("The replay closed again: client_log says why")
        return "Opened $file\n" + describe(replay)
    }

    private fun close(): String {
        val layer = idle()
        if (ClientTools.onClient { layer.replay() } == null) throw ToolFailure("No replay open")
        val closing = submit { layer.closeReplay() }
        waitUntil(30_000, closing) { minecraft -> minecraft.level == null } ?: throw ToolFailure("Still in the replay after 30 s")
        return "Left the replay for the title screen; client_connect joins a server"
    }

    private fun seek(args: JsonObject): String {
        val layer = idle()
        val target = time(args, "at", "tick")
        val play = args["play"].bool()
        val speed = args["speed"].double()?.also { if (it <= 0 || it > 100) throw ToolFailure("speed: above 0, at most 100") }
        if (target == null && play == null && speed == null) throw ToolFailure("Give at (seconds) or tick, play, or speed")
        val total = ClientTools.onClient {
            val replay = layer.replay() ?: throw ToolFailure("No replay open: flashback_open one")
            layer.seek(target, play?.not(), speed?.toFloat())
            replay.totalTicks
        }
        if (target != null) {
            val tick = target.coerceIn(0, total)
            // A playing replay goes on from where it landed: it is there once it is at the tick or just past it (it is
            // asked every 250 ms, 5 ticks of replay), never exactly on it. A paused one stops on the tick itself.
            waitUntil(30_000, null) { layer.replay()?.let { it.tick == tick || (!it.paused && it.tick in tick..tick + PASSED) } == true }
                ?: throw ToolFailure("The replay didn't reach tick $tick in 30 s")
            // the camera keyframes are applied on the next frames
            Thread.sleep(150)
        }
        return describe(ClientTools.onClient { layer.replay() } ?: throw ToolFailure("No replay open"))
    }

    // --- flashback_camera ---

    private fun camera(args: JsonObject): String {
        val layer = idle()
        val defaultEasing = easing(args["easing"].str() ?: "smooth")
        val keys = args["keyframes"].arr()?.mapIndexed { i, e -> key(e.obj() ?: throw ToolFailure("keyframes[$i] isn't an object"), i, defaultEasing) }.orEmpty().sortedBy { it.tick }
        if (keys.isEmpty() && args["clear"].bool() != true) throw ToolFailure("Give keyframes, or clear: true to remove the camera tracks")
        if (keys.map { it.tick }.toSet().size != keys.size) throw ToolFailure("Two keys at one tick")
        if (keys.any { it.follow != null } && keys.any { it.follow == null }) throw ToolFailure("Keys are all fixed (x, y, z) or all following (follow): Flashback keeps them on two tracks")
        val (eye, replay) = ClientTools.onClient {
            val replay = layer.replay() ?: throw ToolFailure("No replay open: flashback_open one")
            keys.firstOrNull { it.tick > replay.totalTicks }?.let { throw ToolFailure("A key at tick ${it.tick} is past the replay's end (${replay.totalTicks})") }
            layer.setCamera(keys) to layer.replay()
        }
        if (keys.isEmpty()) return "Removed the camera tracks"
        val fov = keys.count { it.fov != null }
        return "Camera: ${keys.size} ${if (keys.first().follow != null) "following" else "fixed"} keys from ${seconds(keys.first().tick)} to ${seconds(keys.last().tick)} " +
            "(ticks ${keys.first().tick}-${keys.last().tick})" + (if (fov > 0) ", an FOV track of $fov keys" else "") +
            (if (keys.first().follow == null) "; positions are the eye (Flashback keeps the feet, %.2f lower)".format(Locale.ROOT, eye) else "") +
            ". One undo step in Flashback's editor. To check a shot: flashback_seek to its time, then client_screenshot hide_hud." +
            (replay?.let { "\n" + describe(it) } ?: "")
    }

    private fun key(o: JsonObject, i: Int, defaultEasing: String): CameraKey {
        val tick = time(o, "t", "tick") ?: throw ToolFailure("keyframes[$i]: give t (seconds) or tick")
        val easing = o["easing"].str()?.let(::easing) ?: defaultEasing
        val fov = o["fov"].double()?.also { if (it <= 0 || it >= 180) throw ToolFailure("keyframes[$i]: fov between 0 and 180") }?.toFloat()
        val roll = o["roll"].double()?.toFloat() ?: 0f
        o["follow"].str()?.let { ref ->
            val part = (o["part"].str() ?: "body").lowercase().also { if (it !in FlashbackLayer.PARTS) throw ToolFailure("keyframes[$i]: part is ${FlashbackLayer.PARTS.joinToString()}") }
            val follow = Follow(entity(ref), part, vec(o["offset"], "keyframes[$i].offset") ?: Vec3.ZERO,
                vec(o["view_offset"], "keyframes[$i].view_offset") ?: Vec3(0.0, 0.0, 4.0),
                o["yaw_offset"].double()?.toFloat() ?: 0f, o["pitch_offset"].double()?.toFloat() ?: 0f)
            return CameraKey(tick, null, 0f, 0f, roll, fov, easing, follow)
        }
        val x = o["x"].double(); val y = o["y"].double(); val z = o["z"].double()
        if (x == null || y == null || z == null) throw ToolFailure("keyframes[$i]: give x, y, z (or follow)")
        val eye = Vec3(x, y, z)
        val (yaw, pitch) = vec(o["look_at"], "keyframes[$i].look_at")?.let { look(eye, it) }
            ?: ((o["yaw"].double()?.toFloat() ?: 0f) to (o["pitch"].double()?.toFloat() ?: 0f))
        return CameraKey(tick, eye, yaw, pitch.coerceIn(-90f, 90f), roll, fov, easing, null)
    }

    /** The yaw and pitch that look from [eye] at [target], as Minecraft counts them. */
    private fun look(eye: Vec3, target: Vec3): Pair<Float, Float> {
        val d = target.subtract(eye)
        val yaw = Math.toDegrees(atan2(-d.x, d.z)).toFloat()
        val pitch = Math.toDegrees(-atan2(d.y, sqrt(d.x * d.x + d.z * d.z))).toFloat()
        return yaw to pitch
    }

    private fun easing(name: String): String = name.lowercase().also { if (it !in FlashbackLayer.EASINGS) throw ToolFailure("easing: ${FlashbackLayer.EASINGS.joinToString()}") }

    // --- flashback_visibility ---

    private fun visibility(args: JsonObject): String {
        val layer = idle()
        val v = ClientTools.onClient {
            layer.replay() ?: throw ToolFailure("No replay open: flashback_open one")
            layer.visibility { s ->
                args["hud"].bool()?.let { s.chat = it; s.bossBar = it; s.titles = it; s.scoreboard = it; s.actionBar = it; s.hotbar = it }
                args["chat"].bool()?.let { s.chat = it }
                args["boss_bar"].bool()?.let { s.bossBar = it }
                args["titles"].bool()?.let { s.titles = it }
                args["scoreboard"].bool()?.let { s.scoreboard = it }
                args["action_bar"].bool()?.let { s.actionBar = it }
                args["hotbar"].bool()?.let { s.hotbar = it }
                args["name_tags"].bool()?.let { s.nameTags = it }
                args["entities"].bool()?.let { s.entities = it }
                args["players"].bool()?.let { s.players = it }
                args["particles"].bool()?.let { s.particles = it }
                args["sky"].bool()?.let { s.sky = it }
                args["spectators"].bool()?.let { s.spectators = it }
                args["glow"].bool()?.let { s.glow = it }
                change(s.hidden, args["hide"], args["show"], ::entity)
                change(s.hiddenNameTags, args["hide_name_tags"], args["show_name_tags"], ::entity)
                change(s.hiddenTypes, args["hide_types"], args["show_types"]) { if (':' in it) it.lowercase() else "minecraft:${it.lowercase()}" }
            }
        }
        fun on(b: Boolean) = if (b) "shown" else "hidden"
        val names = ClientTools.onClient { (v.hidden + v.hiddenNameTags).associateWith { name(it) } }
        return listOf(
            "HUD (exports draw it only with hud: true): chat ${on(v.chat)}, boss bar ${on(v.bossBar)}, titles ${on(v.titles)}, scoreboard ${on(v.scoreboard)}, " +
                "action bar ${on(v.actionBar)}, hotbar ${on(v.hotbar)}",
            "Name tags ${on(v.nameTags)}, entities ${on(v.entities)}, players ${on(v.players)}, particles ${on(v.particles)}, sky ${on(v.sky)}, " +
                "spectators ${on(v.spectators)}, glowing outlines ${on(v.glow)}",
            "Hidden entities: " + v.hidden.joinToString { names[it] ?: it.toString() }.ifEmpty { "none" },
            "Hidden name tags: " + v.hiddenNameTags.joinToString { names[it] ?: it.toString() }.ifEmpty { "none" },
            "Hidden entity types: " + v.hiddenTypes.joinToString().ifEmpty { "none" },
        ).joinToString("\n")
    }

    private fun <T> change(set: MutableSet<T>, hide: JsonElement?, show: JsonElement?, parse: (String) -> T) {
        val shown = list(show)
        if (shown.any { it.equals("all", true) }) set.clear() else shown.forEach { set.remove(parse(it)) }
        list(hide).forEach { set.add(parse(it)) }
    }

    private fun list(e: JsonElement?): List<String> = when (e) {
        null -> emptyList()
        is JsonPrimitive -> listOfNotNull(e.str())
        else -> e.arr()?.mapNotNull { it.str() } ?: throw ToolFailure("A list of strings")
    }

    /** An entity of the replay by UUID, or a player's (or a named entity's) name. On the client thread for names. */
    private fun entity(ref: String): UUID {
        runCatching { UUID.fromString(ref) }.getOrNull()?.let { return it }
        return ClientTools.onClient {
            val level = Minecraft.getInstance().level ?: throw ToolFailure("No replay open")
            level.players().firstOrNull { it.name.string.equals(ref, true) }?.uuid
                ?: level.entitiesForRendering().firstOrNull { it.customName?.string.equals(ref, true) }?.uuid
                ?: throw ToolFailure("No player or named entity \"$ref\" in the replay now: give its UUID (client_entities lists them)")
        }
    }

    private fun name(uuid: UUID): String? = Minecraft.getInstance().level?.entitiesForRendering()?.firstOrNull { it.uuid == uuid }
        ?.let { "${it.name.string} ($uuid)" }

    // --- flashback_effects ---

    private fun effects(args: JsonObject): String {
        val layer = idle()
        fun ids(key: String) = list(args[key]).map { it.trim() }.filter { it.isNotEmpty() }.map { id ->
            (Identifier.tryParse(if (':' in id) id else "minecraft:$id") ?: throw ToolFailure("$key: \"$id\" isn't an id")).toString()
        }
        val set = args["set"]?.let { ids("set") }
        val add = ids("add")
        val remove = ids("remove").toSet()
        val (e, unknown) = ClientTools.onClient {
            layer.replay() ?: throw ToolFailure("No replay open: flashback_open one")
            val effects = layer.effects { e ->
                if (args["clear"].bool() == true) { e.set = null; e.added = emptyList() }
                set?.let { e.set = it.distinct() }
                if (add.isNotEmpty()) e.added = (e.added + add).distinct()
                if (remove.isNotEmpty()) { e.set = e.set?.minus(remove); e.added = e.added - remove }
            }
            val declared = Mc.availablePostEffects().map { it.toString() }.toSet()
            effects to (effects.set.orEmpty() + effects.added).filter { it !in declared }
        }
        fun names(list: List<String>) = list.joinToString().ifEmpty { "none" }
        return listOfNotNull(
            "Recorded at this time: ${names(e.recorded)}" + if (e.set != null) " (not drawn: set by hand)" else "",
            e.set?.let { "Set by hand for the whole replay: ${names(it)}" },
            e.added.takeIf { it.isNotEmpty() }?.let { "Added by hand: ${names(it)}" },
            "Drawn: ${names(e.drawn)} (client_post_effects says which failed to load)",
            unknown.takeIf { it.isNotEmpty() }?.let { "Not declared by the loaded resource packs (nothing drawn for them): ${it.joinToString()}" },
        ).joinToString("\n")
    }

    // --- flashback_export ---

    private fun export(args: JsonObject): String {
        val layer = idle()
        val replay = ClientTools.onClient { layer.replay() } ?: throw ToolFailure("No replay open: flashback_open one")
        val span = replay.keyframeSpan?.takeIf { it.last > it.first }
        val start = time(args, "start", "start_tick") ?: replay.exportRange?.first ?: span?.first ?: 0
        val end = time(args, "end", "end_tick") ?: replay.exportRange?.last ?: span?.last ?: replay.totalTicks
        if (start < 0 || end > replay.totalTicks || end <= start) throw ToolFailure("The range is ticks $start-$end: within 0-${replay.totalTicks}, its end after its start")
        val width = even(args["width"].int() ?: 1920, "width")
        val height = even(args["height"].int() ?: 1080, "height")
        val fps = (args["fps"].double() ?: 60.0).also { if (it < 1 || it > 1000) throw ToolFailure("fps: 1 to 1000") }
        val speed = args["speed"].double()?.also { if (it < 0.01 || it > 100) throw ToolFailure("speed: 0.01 to 100") }
        val container = (args["container"].str() ?: "mp4").lowercase().let { if (it == "png_sequence") "png" else it }
        val exports = FabricLoader.getInstance().gameDir.resolve("flashback").resolve("exports")
        val output = (args["output"].str()?.let { exports.resolve(it) }
            ?: exports.resolve("${FileUtil.sanitizeName(replay.name).ifBlank { "replay" }}-${LocalDateTime.now().format(STAMP)}" + if (container == "png") "" else ".$container"))
            .toAbsolutePath().normalize()
        val request = FlashbackLayer.ExportRequest(start, end, width, height, fps, output, container, args["codec"].str(), args["encoder"].str(),
            bitrate(args["bitrate"].str() ?: "20m"), speed, args["audio"].bool() == true, args["hud"].bool() == true, args["ssaa"].bool() == true)
        val video = (end - start) / 20.0 / (speed ?: 1.0)
        val frames = ceil(video * fps).toInt()
        // the first export loads Flashback's FFmpeg: longer than a tool's usual wait on the client
        val starting = submit { layer.startExport(request) }
        try {
            starting.get(60, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } catch (_: java.util.concurrent.TimeoutException) {
            started = Started(output, frames, System.currentTimeMillis(), video)
            throw ToolFailure("Flashback is still preparing the export after 60 s: flashback_status says when it runs")
        }
        started = Started(output, frames, System.currentTimeMillis(), video)
        return ("Exporting replay ticks %d-%d (%s of replay%s) at %dx%d, %s fps: about %d frames, a %.1f s video, to %s. It starts on the next " +
            "frame and holds the game until it ends: flashback_status shows its progress, then the file.").format(Locale.ROOT, start, end,
            seconds(end - start), speed?.let { ", speed %sx".format(Locale.ROOT, it) } ?: "", width, height, fps.toString().removeSuffix(".0"), frames, video, output)
    }

    private fun even(n: Int, name: String): Int {
        if (n < 16 || n > 16384) throw ToolFailure("$name: 16 to 16384 pixels")
        return n + n % 2
    }

    /** `20m`, `8000k`, `2500000`: bits per second; 0 for the encoder's best. */
    private fun bitrate(text: String): Int {
        val t = text.trim().lowercase()
        val unit = when (t.lastOrNull()) { 'k' -> 1_000.0; 'm' -> 1_000_000.0; 'g' -> 1_000_000_000.0; else -> 1.0 }
        val number = (if (unit == 1.0) t else t.dropLast(1)).toDoubleOrNull() ?: throw ToolFailure("bitrate: like 20m, 8000k or 0")
        return (number * unit).toLong().coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    // --- helpers ---

    /** A time in [args]: [seconds] (as ticks, 20 a second) or [ticks], or null. */
    private fun time(args: JsonObject, seconds: String, ticks: String): Int? =
        args[ticks].int() ?: args[seconds].double()?.let { Math.round(it * 20).toInt() }

    private fun seconds(ticks: Int) = "%.2f s".format(Locale.ROOT, ticks / 20.0)

    private fun vec(e: JsonElement?, what: String): Vec3? {
        val a = e?.arr() ?: return null
        val n = a.map { it.double() ?: throw ToolFailure("$what: [x, y, z]") }
        if (n.size != 3) throw ToolFailure("$what: [x, y, z]")
        return Vec3(n[0], n[1], n[2])
    }

    /** Runs [block] on the client thread without waiting for it: it may hold the thread longer than a tool waits there. */
    private fun submit(block: () -> Unit): CompletableFuture<Unit> {
        val done = CompletableFuture<Unit>()
        Minecraft.getInstance().execute {
            try {
                block()
                done.complete(Unit)
            } catch (e: Throwable) {
                done.completeExceptionally(e)
            }
        }
        return done
    }

    /**
     * Waits up to [timeoutMs] for [ready], asked on the client thread, failing at once when [task] failed. Null when it
     * timed out. An ask unanswered for a second is asked again: leaving a world drops the client's queued tasks, and the
     * thread may be busy loading meanwhile.
     */
    private fun waitUntil(timeoutMs: Long, task: CompletableFuture<Unit>?, ready: (Minecraft) -> Boolean): Unit? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var ask: CompletableFuture<Boolean>? = null
        var askedAt = 0L
        while (System.currentTimeMillis() < deadline) {
            if (task != null && task.isCompletedExceptionally) {
                val cause = runCatching { task.get() }.exceptionOrNull()?.let { it.cause ?: it }
                throw ToolFailure("Flashback failed: ${cause?.message ?: cause?.javaClass?.simpleName} (client_log has the trace)")
            }
            val current = ask?.takeIf { System.currentTimeMillis() - askedAt < 1000 } ?: CompletableFuture<Boolean>().also { future ->
                ask = future
                askedAt = System.currentTimeMillis()
                Minecraft.getInstance().execute { future.complete(runCatching { ready(Minecraft.getInstance()) }.getOrDefault(false)) }
            }
            val answer = runCatching { current.get(250, TimeUnit.MILLISECONDS) }.getOrNull()
            if (answer == true) return Unit
            if (answer == false) {
                ask = null
                Thread.sleep(250)
            }
        }
        return null
    }

    private fun <T> onClientOrNull(block: () -> T): T? = runCatching { ClientTools.onClient(block) }.getOrNull()

    private fun prop(type: String, description: String) = buildJsonObject {
        put("type", type)
        if (description.isNotEmpty()) put("description", description)
    }

    private fun numberList(description: String) = buildJsonObject {
        put("type", "array"); put("items", buildJsonObject { put("type", "number") }); put("description", description)
    }

    private fun stringList(description: String) = buildJsonObject {
        put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("description", description)
    }

    private fun schema(vararg props: Pair<String, JsonObject>) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { props.forEach { (name, p) -> put(name, p) } })
    }
}
