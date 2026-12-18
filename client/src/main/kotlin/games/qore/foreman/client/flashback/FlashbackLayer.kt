package games.qore.foreman.client.flashback

import net.minecraft.world.phys.Vec3
import java.nio.file.Path
import java.util.UUID

/**
 * Flashback, the replay mod, as the flashback_* tools ([FlashbackTools]) drive it. Flashback has no API: the version
 * layer implements this against the one Flashback release it is compiled for ([games.qore.foreman.client.mc.Mc.FLASHBACK]),
 * reaching into its classes, so it is only asked for once that release is the one installed. Calls run on the client
 * thread unless they say otherwise.
 */
interface FlashbackLayer {
    /** Where Flashback saves replays. Any thread. */
    val replayFolder: Path

    /** The recording in progress, or null. */
    fun recording(): Recording?

    /** Starts recording what the client receives; why Flashback didn't, or null when it records. */
    fun startRecording(): String?

    /** Throws the recording in progress away. */
    fun cancelRecording()

    /**
     * Ends the recording in progress and writes it to [file] as the replay [name]. From a tool's thread, not the
     * client's: the recording is detached on the client thread, then written once Flashback's writer has finished.
     */
    fun stopRecording(file: Path, name: String)

    /** The replay open in Flashback's editor, or null. */
    fun replay(): Replay?

    /** Opens a replay file in the editor, leaving the world or server the player is in. Blocks while it loads. */
    fun openReplay(file: Path)

    /** Leaves the replay for the title screen. */
    fun closeReplay()

    /** Moves the replay to [tick], pauses or plays it, sets its playback [speed] (1 = real time); null keeps each. */
    fun seek(tick: Int?, paused: Boolean?, speed: Float?)

    /**
     * Replaces the camera tracks of the replay's current scene (fixed camera, orbit, entity tracking; and the FOV track
     * when a key sets one) with [keys], all fixed or all following, as one step of Flashback's undo history. No keys:
     * only removes them. Returns the eye height a fixed key's position was lowered by (Flashback keys the viewer's feet).
     */
    fun setCamera(keys: List<CameraKey>): Double

    /** What the replay shows and hides, after [change] (applied and saved with the replay's editor state). */
    fun visibility(change: (Visibility) -> Unit): Visibility

    /**
     * The post effects the replay draws ([Effects]), after [change] of the hand-set ones (saved for the replay). Flashback
     * records the server's post effects but doesn't play them back: the version layer does, at their time.
     */
    fun effects(change: (Effects) -> Unit): Effects

    /** The video formats this Flashback can write here: container to its codecs. */
    fun formats(): Map<String, List<String>>

    /** Queues [request] as Flashback's next export: it starts on a following frame and holds the client thread while it runs. */
    fun startExport(request: ExportRequest)

    /** The export waiting or running, or null. Any thread: an export holds the client thread. */
    fun export(): ExportProgress?

    data class Recording(val ticks: Int?, val paused: Boolean)

    data class Replay(
        val name: String,
        /** The file it was opened from, when Flashback knows it. */
        val file: Path?,
        val tick: Int,
        val totalTicks: Int,
        val paused: Boolean,
        /** Playback speed in the editor, 1 = real time. */
        val speed: Float,
        val tracks: List<Track>,
        /** The first and last tick of the enabled tracks' keyframes, null without any. */
        val keyframeSpan: IntRange?,
        /** The scene's export range set on the timeline, null when unset. */
        val exportRange: IntRange?,
        /** The world clocks the client has now (the day's, and those a datapack's timelines read), as the replay set them. */
        val clocks: List<Clock> = emptyList(),
    )

    /** A world clock: its id, its time in ticks, how fast it runs (0: stopped). */
    data class Clock(val id: String, val ticks: Long, val rate: Float)

    /** A keyframe track: Flashback's type id (CAMERA, TRACK_ENTITY, FOV, SPEED…) and its keyframes' ticks. */
    data class Track(val type: String, val ticks: List<Int>, val enabled: Boolean)

    /**
     * A camera keyframe at a replay [tick]: a fixed camera ([position] of the eye, [yaw], [pitch], [roll]) or one
     * [follow]ing an entity. [easing]: how it moves on to the next key, one of [EASINGS].
     */
    data class CameraKey(
        val tick: Int,
        val position: Vec3?,
        val yaw: Float,
        val pitch: Float,
        val roll: Float,
        val fov: Float?,
        val easing: String,
        val follow: Follow?,
    )

    /**
     * The camera kept on an entity's [part] (head, body or root): moved by [offset] in the world and [viewOffset]
     * (right, up, behind) along where the part faces, turned by [yawOffset] and [pitchOffset].
     */
    data class Follow(val entity: UUID, val part: String, val offset: Vec3, val viewOffset: Vec3, val yawOffset: Float, val pitchOffset: Float)

    /** What a replay shows: HUD parts, name tags, kinds of things, and entities or entity types hidden. */
    data class Visibility(
        var chat: Boolean,
        var bossBar: Boolean,
        var titles: Boolean,
        var scoreboard: Boolean,
        var actionBar: Boolean,
        var hotbar: Boolean,
        var nameTags: Boolean,
        var entities: Boolean,
        var players: Boolean,
        var particles: Boolean,
        var sky: Boolean,
        var spectators: Boolean,
        /** Glowing outlines (an entity Flashback's entity menu forces to glow keeps its own). */
        var glow: Boolean,
        val hidden: MutableSet<UUID>,
        val hiddenNameTags: MutableSet<UUID>,
        val hiddenTypes: MutableSet<String>,
    )

    /**
     * A replay's post effects (ids, `namespace:path`): [recorded], what its packets set at this time; [set] by hand in
     * their place for the whole replay (empty: none), null for the recorded ones; [added] by hand on top; [drawn], the
     * ones the client applies now.
     */
    data class Effects(val recorded: List<String>, var set: List<String>?, var added: List<String>, val drawn: List<String>)

    data class ExportRequest(
        val start: Int,
        val end: Int,
        val width: Int,
        val height: Int,
        val fps: Double,
        val output: Path,
        val container: String,
        val codec: String?,
        val encoder: String?,
        /** Bits per second, 0 for the encoder's best. */
        val bitrate: Int,
        /** Replay speed while exporting (0.25: a quarter, rendered frame by frame), null to keep the replay's own. */
        val speed: Double?,
        val audio: Boolean,
        val hud: Boolean,
        val ssaa: Boolean,
    )

    data class ExportProgress(val output: Path, val running: Boolean, val frame: Int, val frames: Int, val start: Int, val end: Int)

    companion object {
        /** Flashback's interpolations, as keys take them. */
        val EASINGS = listOf("smooth", "linear", "ease_in", "ease_out", "ease_in_out", "hold", "hermite")
        val PARTS = listOf("head", "body", "root")
    }
}
