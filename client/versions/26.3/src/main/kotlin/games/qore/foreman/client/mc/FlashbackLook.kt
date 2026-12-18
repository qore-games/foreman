package games.qore.foreman.client.mc

import com.moulberry.flashback.Flashback
import com.moulberry.flashback.combo_options.GlowingOverride
import com.moulberry.flashback.state.EditorStateManager
import games.qore.foreman.client.config.Config
import games.qore.foreman.client.util.PRETTY_JSON
import kotlinx.serialization.Serializable
import net.minecraft.resources.Identifier
import net.minecraft.world.entity.Entity
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.UUID

/**
 * What a Flashback replay shows besides Flashback's own state ([FlashbackMc], its mixins in `mc/mixin/flashback`): the
 * post effects the recording client had, which Flashback 0.50.0 records as packets but drops on playback, played back
 * at their time (and written into each snapshot, so a seek finds them); the ones set by hand for a replay; and whether
 * entities draw their glowing outline. The hand-set part is saved per replay in `config/foreman/flashback/<replay>.json`.
 */
internal object FlashbackLook {
    private val logger = LoggerFactory.getLogger("foreman")
    private val dir = Config.dir.resolve("flashback")

    /** What the replay's packets set last: written on the replay server's thread, read by the client's. */
    @Volatile var recorded: List<Identifier> = emptyList()

    /** The settings of the replay [settingsFor]. */
    @Volatile private var settings = Settings()
    @Volatile private var settingsFor: UUID? = null

    /** A replay's hand-set look: post effects [set] in place of the recorded ones (empty: none), or [add]ed on top; [glow] outlines. */
    @Serializable
    data class Settings(val set: List<String>? = null, val add: List<String> = emptyList(), val glow: Boolean = true) {
        @kotlinx.serialization.Transient val setIds: List<Identifier>? = set?.mapNotNull(Identifier::tryParse)
        @kotlinx.serialization.Transient val addIds: List<Identifier> = add.mapNotNull(Identifier::tryParse)
    }

    /** The post effects the open replay applies now: the recorded ones or the hand-set ones, and the added ones. */
    fun postEffects(): List<Identifier> {
        val s = settings()
        val base = s.setIds ?: recorded
        return if (s.addIds.isEmpty()) base else (base + s.addIds).distinct()
    }

    /** Whether [entity] draws its glowing outline as it would: outlines on, or Flashback's entity menu forcing it. */
    fun glows(entity: Entity): Boolean {
        if (settings().glow) return true
        return EditorStateManager.getCurrent()?.glowingOverride?.get(entity.uuid) == GlowingOverride.FORCE_GLOW
    }

    /** The open replay's settings, read from its file the first time they are asked for. */
    fun settings(): Settings {
        val replay = Flashback.getReplayServer()?.metadata?.replayIdentifier ?: return settings
        if (replay != settingsFor) {
            settings = load(replay)
            settingsFor = replay
        }
        return settings
    }

    /** Changes the open replay's settings and saves them. */
    fun update(change: (Settings) -> Settings): Settings {
        val replay = Flashback.getReplayServer()?.metadata?.replayIdentifier ?: error("No replay open")
        val changed = change(settings())
        settings = changed
        settingsFor = replay
        val file = dir.resolve("$replay.json")
        if (changed == Settings()) Files.deleteIfExists(file)
        else Files.createDirectories(dir).also { Files.writeString(file, PRETTY_JSON.encodeToString(Settings.serializer(), changed)) }
        return changed
    }

    private fun load(replay: UUID): Settings {
        val file = dir.resolve("$replay.json")
        if (!Files.isRegularFile(file)) return Settings()
        return runCatching { PRETTY_JSON.decodeFromString(Settings.serializer(), Files.readString(file)) }
            .onFailure { logger.warn("Could not read {}", file, it) }.getOrDefault(Settings())
    }
}
