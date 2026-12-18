package games.qore.foreman.client.mc

import com.moulberry.flashback.Flashback
import com.moulberry.flashback.combo_options.AudioCodec
import com.moulberry.flashback.combo_options.ExportProjection
import com.moulberry.flashback.combo_options.TrackingBodyPart
import com.moulberry.flashback.combo_options.VideoContainer
import com.moulberry.flashback.exporting.ExportJob
import com.moulberry.flashback.exporting.ExportSettings
import com.moulberry.flashback.ext.ClientClockManagerExt
import com.moulberry.flashback.keyframe.Keyframe
import com.moulberry.flashback.keyframe.KeyframeType
import com.moulberry.flashback.keyframe.impl.CameraKeyframe
import com.moulberry.flashback.keyframe.impl.FOVKeyframe
import com.moulberry.flashback.keyframe.impl.TickrateKeyframe
import com.moulberry.flashback.keyframe.impl.TrackEntityKeyframe
import com.moulberry.flashback.keyframe.interpolation.InterpolationType
import com.moulberry.flashback.keyframe.types.CameraKeyframeType
import com.moulberry.flashback.keyframe.types.FOVKeyframeType
import com.moulberry.flashback.keyframe.types.SpeedKeyframeType
import com.moulberry.flashback.keyframe.types.TimelapseKeyframeType
import com.moulberry.flashback.keyframe.types.TrackEntityKeyframeType
import com.moulberry.flashback.record.Recorder
import com.moulberry.flashback.record.ReplayExporter
import com.moulberry.flashback.state.EditorSceneHistoryAction
import com.moulberry.flashback.state.EditorSceneHistoryEntry
import com.moulberry.flashback.state.EditorState
import com.moulberry.flashback.state.EditorStateManager
import com.moulberry.flashback.state.KeyframeTrack
import games.qore.foreman.client.flashback.FlashbackLayer
import games.qore.foreman.client.flashback.FlashbackLayer.CameraKey
import games.qore.foreman.client.flashback.FlashbackLayer.Effects
import games.qore.foreman.client.flashback.FlashbackLayer.ExportProgress
import games.qore.foreman.client.flashback.FlashbackLayer.ExportRequest
import games.qore.foreman.client.flashback.FlashbackLayer.Recording
import games.qore.foreman.client.flashback.FlashbackLayer.Replay
import games.qore.foreman.client.flashback.FlashbackLayer.Track
import games.qore.foreman.client.flashback.FlashbackLayer.Visibility
import games.qore.foreman.client.mcp.ClientTools
import games.qore.foreman.client.mcp.ToolFailure
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.network.chat.Component
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import java.nio.file.Files
import java.nio.file.Path

/**
 * The flashback_* tools' [FlashbackLayer] on Flashback 0.50.0 ([Mc.FLASHBACK]): its recorder, replay server, editor
 * state and export job, as its own screens and windows use them. Loaded only once that release is the one installed.
 */
internal object FlashbackMc : FlashbackLayer {
    /** Camera tracks [setCamera] replaces: a scene shows one camera. */
    private val CAMERA_TRACKS = setOf("CAMERA", "CAMERA_ORBIT", "TRACK_ENTITY")
    /** Tracks setting the replay's speed, left out of an export given its own. */
    private val SPEED_TRACKS = setOf("SPEED", "TIMELAPSE")

    /** The recorder's tick count: private, read for the status only. */
    private val writtenTicks = runCatching { Recorder::class.java.getDeclaredField("writtenTicks").apply { isAccessible = true } }.getOrNull()

    override val replayFolder: Path get() = Flashback.getReplayFolder()

    override fun recording(): Recording? {
        val recorder = Flashback.RECORDER ?: return null
        return Recording(writtenTicks?.let { runCatching { it.getInt(recorder) }.getOrNull() }, recorder.isPaused)
    }

    override fun startRecording(): String? {
        if (Flashback.isInReplay()) return "A replay is open: recordings are made in a world or on a server"
        Minecraft.getInstance().player ?: return "Not in a world"
        Flashback.getRecordingIncompatibleMods()?.takeIf { it.isNotEmpty() }?.let { return "Flashback won't record with these mods: ${it.joinToString()}" }
        Flashback.startRecordingReplay()
        return if (Flashback.RECORDER == null) "Flashback didn't start recording (see client_log)" else null
    }

    override fun cancelRecording() {
        if (Flashback.RECORDER == null) throw ToolFailure("Not recording")
        Flashback.cancelRecordingReplay()
    }

    override fun stopRecording(file: Path, name: String) {
        // as Flashback's own finish, but saved to the file asked for, without its save screen
        val recorder = ClientTools.onClient {
            val recorder = Flashback.RECORDER ?: throw ToolFailure("Not recording")
            Flashback.RECORDER = null
            recorder.endTickWithContext(true)
            recorder
        }
        ReplayExporter.export(recorder.finish(), file, name)
    }

    override fun replay(): Replay? {
        val server = Flashback.getReplayServer() ?: return null
        val state = EditorStateManager.getCurrent() ?: return null
        val tracks = read(state) { scene -> scene.keyframeTracks.map { Track(it.keyframeType.id(), it.keyframesByTick.keys.toList(), it.enabled) } }
        val span = state.firstAndLastTicksInTracks.let { if (it.start() < 0) null else it.start()..maxOf(it.start(), it.end()) }
        val range = state.exportStartAndEnd.let { if (it.start() < 0) null else it.start()..it.end() }
        return Replay(server.metadata.name, Flashback.getConfig().internal.recentReplays.firstOrNull()?.let(Path::of), server.replayTick,
            server.totalReplayTicks, server.replayPaused, server.getDesiredTickRate(true) / 20f, tracks, span, range, clocks())
    }

    /** The client's world clocks, read through Flashback's own accessor (the one its snapshots record them with). */
    private fun clocks(): List<FlashbackLayer.Clock> {
        val clocks = Minecraft.getInstance().level?.clockManager() as? ClientClockManagerExt ?: return emptyList()
        return clocks.`flashback$encodeClockUpdates`().map { (clock, state) ->
            FlashbackLayer.Clock(clock.unwrapKey().map { it.identifier().toString() }.orElse("?"), state.totalTicks(), state.rate())
        }.sortedBy { it.id }
    }

    override fun openReplay(file: Path) = Flashback.openReplayWorld(file)

    override fun closeReplay() {
        // Flashback's File > Exit replay, to the title screen
        val minecraft = Minecraft.getInstance()
        minecraft.level?.disconnect(Component.empty())
        minecraft.disconnectWithProgressScreen()
        minecraft.gui.setScreen(TitleScreen())
    }

    override fun seek(tick: Int?, paused: Boolean?, speed: Float?) {
        val server = Flashback.getReplayServer() ?: throw ToolFailure("No replay open")
        tick?.let {
            server.goToReplayTick(it.coerceIn(0, server.totalReplayTicks))
            // as the timeline's steps: the camera keyframes move the view there, paused too
            server.forceApplyKeyframes.set(true)
        }
        paused?.let { server.replayPaused = it }
        speed?.let { server.setDesiredTickRate(it * 20f, true) }
    }

    override fun setCamera(keys: List<CameraKey>): Double {
        val state = editorState()
        val eye = Minecraft.getInstance().player?.eyeHeight?.toDouble() ?: 1.62
        val type: KeyframeType<*> = if (keys.any { it.follow != null }) TrackEntityKeyframeType.INSTANCE else CameraKeyframeType.INSTANCE
        val fovKeys = keys.filter { it.fov != null }
        val replaced = if (keys.isEmpty() || fovKeys.isNotEmpty()) CAMERA_TRACKS + "FOV" else CAMERA_TRACKS
        write(state) { scene ->
            val old = scene.keyframeTracks.withIndex().filter { it.value.keyframeType.id() in replaced }
            val redo = mutableListOf<EditorSceneHistoryAction>()
            val undo = mutableListOf<EditorSceneHistoryAction>()
            old.reversed().forEach { redo += EditorSceneHistoryAction.RemoveTrack(it.value.keyframeType, it.index) }
            val added = mutableListOf<Pair<KeyframeType<*>, Int>>()
            fun add(type: KeyframeType<*>, keyframes: Map<Int, Keyframe>) {
                val index = scene.keyframeTracks.size - old.size + added.size
                redo += EditorSceneHistoryAction.AddTrack(type, index)
                keyframes.forEach { (tick, keyframe) -> redo += EditorSceneHistoryAction.SetKeyframe(type, index, tick, keyframe) }
                added += type to index
            }
            if (keys.isNotEmpty()) add(type, keys.associate { it.tick to keyframe(it, eye) })
            if (fovKeys.isNotEmpty()) add(FOVKeyframeType.INSTANCE, fovKeys.associate { it.tick to FOVKeyframe(it.fov!!, interpolation(it.easing)) })
            // undo: the new tracks out, then the old ones back where they were, lowest first
            added.reversed().forEach { (t, index) -> undo += EditorSceneHistoryAction.RemoveTrack(t, index) }
            old.forEach { (index, track) ->
                undo += EditorSceneHistoryAction.AddTrack(track.keyframeType, index)
                track.keyframesByTick.forEach { (tick, keyframe) -> undo += EditorSceneHistoryAction.SetKeyframe(track.keyframeType, index, tick, keyframe.copy()) }
            }
            scene.push(EditorSceneHistoryEntry(undo, redo, "Camera (Foreman)"))
        }
        state.markDirty()
        return eye
    }

    private fun keyframe(key: CameraKey, eye: Double): Keyframe {
        val easing = interpolation(key.easing)
        val follow = key.follow ?: return key.position!!.let { CameraKeyframe(Vector3d(it.x, it.y - eye, it.z), key.yaw, key.pitch, key.roll, easing) }
        return TrackEntityKeyframe(follow.entity, TrackingBodyPart.valueOf(follow.part.uppercase()), follow.yawOffset, follow.pitchOffset,
            vector(follow.offset), vector(follow.viewOffset), key.roll, easing)
    }

    private fun vector(v: Vec3) = Vector3d(v.x, v.y, v.z)

    private fun interpolation(easing: String) = InterpolationType.valueOf(easing.uppercase())

    override fun visibility(change: (Visibility) -> Unit): Visibility {
        val state = editorState()
        val v = state.replayVisuals
        val visibility = Visibility(v.showChat, v.showBossBar, v.showTitleText, v.showScoreboard, v.showActionBar, v.showHotbar,
            v.renderNametags, v.renderEntities, v.renderPlayers, v.renderParticles, v.renderSky, !state.hideAllSpectators,
            FlashbackLook.settings().glow, state.hideDuringExport.toMutableSet(), state.hideNametags.toMutableSet(), state.filteredEntities.toMutableSet())
        change(visibility)
        with(visibility) {
            v.showChat = chat; v.showBossBar = bossBar; v.showTitleText = titles; v.showScoreboard = scoreboard
            v.showActionBar = actionBar; v.showHotbar = hotbar
            v.renderNametags = nameTags; v.renderEntities = entities; v.renderPlayers = players; v.renderParticles = particles; v.renderSky = sky
            state.hideAllSpectators = !spectators
            state.hideDuringExport.apply { clear(); addAll(hidden) }
            state.hideNametags.apply { clear(); addAll(hiddenNameTags) }
            state.filteredEntities.apply { clear(); addAll(hiddenTypes) }
        }
        if (visibility.glow != FlashbackLook.settings().glow) FlashbackLook.update { it.copy(glow = visibility.glow) }
        state.markDirty()
        return visibility
    }

    override fun effects(change: (Effects) -> Unit): Effects {
        editorState()
        val before = FlashbackLook.settings()
        val effects = Effects(FlashbackLook.recorded.map { it.toString() }, before.set, before.add, emptyList())
        change(effects)
        if (effects.set != before.set || effects.added != before.add) FlashbackLook.update { it.copy(set = effects.set, add = effects.added) }
        return effects.copy(drawn = FlashbackLook.postEffects().map { it.toString() })
    }

    override fun formats(): Map<String, List<String>> =
        VideoContainer.findSupportedContainers(false).associate { c -> c.name.lowercase() to c.getSupportedVideoCodecs(false).map { it.name.lowercase() } }

    override fun startExport(request: ExportRequest) {
        if (Flashback.EXPORT_JOB != null) throw ToolFailure("An export is already running")
        val server = Flashback.getReplayServer() ?: throw ToolFailure("No replay open")
        val minecraft = Minecraft.getInstance()
        val player = minecraft.player ?: throw ToolFailure("No replay open")
        if (minecraft.window.isExclusiveFullscreen) throw ToolFailure("Flashback doesn't export in exclusive fullscreen: leave it first")
        val config = Flashback.getConfig().internalExport
        val container = VideoContainer.entries.firstOrNull { it.name.equals(request.container, true) || it.extension().equals(request.container, true) }
            ?: throw ToolFailure("Unknown container ${request.container}: ${formatsText()}")
        val codecs = container.getSupportedVideoCodecs(false)
        if (codecs.isEmpty()) throw ToolFailure("This Flashback can't write ${container.name.lowercase()} here: ${formatsText()}")
        val codec = request.codec?.let { name -> codecs.firstOrNull { it.name.equals(name, true) } ?: throw ToolFailure("${container.name.lowercase()} takes ${codecs.joinToString { it.name.lowercase() }}") }
            ?: codecs.first()
        val encoders = codec.encoders
        val encoder = request.encoder?.let { e -> encoders.firstOrNull { it == e } ?: throw ToolFailure("${codec.name.lowercase()} encoders here: ${encoders.joinToString()}") }
            ?: config.selectedVideoEncoder?.takeIf { it in encoders } ?: encoders.firstOrNull()
        val audio = if (!request.audio) null else container.supportedAudioCodecs.let { codecs -> codecs.firstOrNull { it == AudioCodec.AAC } ?: codecs.firstOrNull() }
            ?: throw ToolFailure("${container.name.lowercase()} takes no audio")
        val state = editorState().copy()
        request.speed?.let { speed(state, request.start, it) }
        val total = server.totalReplayTicks
        val start = request.start.coerceIn(0, total)
        if (container.isImageSequence) Files.createDirectories(request.output) else Files.createDirectories(request.output.toAbsolutePath().parent)
        val settings = ExportSettings(null, state, player.position(), player.yRot, player.xRot, request.width, request.height,
            start, request.end.coerceIn(start, total), ExportProjection.PERSPECTIVE, config.orthographicZoom.firstOrNull() ?: 1f, request.fps,
            config.resetRng, false, container, codec, encoder, request.bitrate, false, request.ssaa, !request.hud, config.stereoAudio, audio,
            request.output, "%04d")
        Flashback.EXPORT_JOB = ExportJob(settings)
    }

    /** The export plays the replay at [speed] from [start] on: its speed tracks off, one of its own holding that speed. */
    private fun speed(state: EditorState, start: Int, speed: Double) = write(state) { scene ->
        scene.keyframeTracks.filter { it.keyframeType.id() in SPEED_TRACKS }.forEach { it.enabled = false }
        scene.keyframeTracks.add(0, KeyframeTrack(SpeedKeyframeType.INSTANCE).apply {
            keyframesByTick[start] = TickrateKeyframe((speed * 20).toFloat(), InterpolationType.HOLD)
        })
    }.also { state.markDirty() }

    private fun formatsText() = formats().entries.joinToString("; ") { (c, codecs) -> "$c (${codecs.joinToString()})" }

    override fun export(): ExportProgress? {
        val job = Flashback.EXPORT_JOB ?: return null
        val s = job.settings
        return ExportProgress(s.output(), job.isRunning, job.progressCount, job.progressOutOf, s.startTick(), s.endTick())
    }

    private fun editorState(): EditorState {
        if (Flashback.getReplayServer() == null) throw ToolFailure("No replay open: flashback_open one")
        return EditorStateManager.getCurrent() ?: throw ToolFailure("No replay open: flashback_open one")
    }

    private fun <T> read(state: EditorState, block: (com.moulberry.flashback.state.EditorScene) -> T): T {
        val stamp = state.acquireRead()
        try {
            return block(state.getCurrentScene(stamp))
        } finally {
            state.release(stamp)
        }
    }

    private fun <T> write(state: EditorState, block: (com.moulberry.flashback.state.EditorScene) -> T): T {
        val stamp = state.acquireWrite()
        try {
            return block(state.getCurrentScene(stamp))
        } finally {
            state.release(stamp)
        }
    }
}
