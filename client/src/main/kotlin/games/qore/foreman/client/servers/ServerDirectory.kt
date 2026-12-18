package games.qore.foreman.client.servers

import games.qore.foreman.client.config.Config
import games.qore.foreman.client.util.JSON
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * Servers another program on this computer lists for the player to join (a launcher's dev servers, a local test
 * network): a JSON file named by the Servers page's setting, else by the `foreman.servers` system property, read again
 * when it changes. Its format is in the docs (client/servers.md). Read only while the page, a button or a join asks.
 */
object ServerDirectory {
    const val PROPERTY = "foreman.servers"

    /** How a player reaches a server: [address], then [then] (a command, no slash) once in game when it landed elsewhere. */
    @Serializable
    data class Join(val address: String, val then: String? = null, val via: String? = null)

    @Serializable
    data class Entry(
        val id: String,
        val name: String? = null,
        val group: String? = null,
        val description: String? = null,
        /** `running`, `starting`, `stopping`, `stopped`, `crashed`; none: unknown, joined as if running. */
        val state: String? = null,
        val players: Int? = null,
        @SerialName("max_players") val maxPlayers: Int? = null,
        /** The server's own game port: the one its Foreman reports, to tell which server the player is on. */
        val port: Int? = null,
        val join: Join? = null,
        /** What [Control] accepts for it now: `start`, `stop`, `restart`. */
        val actions: List<String> = emptyList(),
    ) {
        val label get() = name ?: id
        val stopped get() = state == "stopped" || state == "crashed"
        val running get() = state == null || state == "running"
    }

    /** Where actions go: `POST url` with `{server, action}` and the token as a bearer. */
    @Serializable
    data class Control(val url: String, val token: String? = null)

    @Serializable
    data class Document(
        val version: Int = 1,
        val source: String? = null,
        /** The process keeping the file up to date: gone, the states are old. */
        val pid: Long? = null,
        val control: Control? = null,
        val servers: List<Entry> = emptyList(),
    )

    /** The list as last read: [doc], or [error] saying why there is none; [stale] when its program isn't running. */
    class Snapshot(val path: Path?, val doc: Document?, val error: String?, val stale: Boolean)

    private var snapshot = Snapshot(null, null, null, false)
    private var modified: FileTime? = null
    private var checked = 0L

    /** The file: the setting's, else the system property's; null when neither names one. */
    val path: Path?
        get() = (Config.settings.servers.file.trim().ifEmpty { null } ?: property)?.let { runCatching { Path.of(it) }.getOrNull() }

    /** What the game was started with, for the setting's hint. */
    val property: String? = System.getProperty(PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }

    /** The list now: the file read again when it changed, looked at twice a second at most. */
    fun current(): Snapshot {
        val now = System.currentTimeMillis()
        val file = path
        if (file == snapshot.path && now - checked < 500) return snapshot
        checked = now
        if (file == null) return Snapshot(null, null, null, false).also { snapshot = it; modified = null }
        val time = runCatching { Files.getLastModifiedTime(file) }.getOrNull()
            ?: return Snapshot(file, null, "No file at $file yet", false).also { snapshot = it; modified = null }
        if (file != snapshot.path || time != modified) {
            modified = time
            snapshot = runCatching { JSON.decodeFromString(Document.serializer(), Files.readString(file)) }.fold(
                { Snapshot(file, it, null, false) },
                { Snapshot(file, null, "Couldn't read $file: ${it.message}", false) },
            )
        }
        val pid = snapshot.doc?.pid
        val stale = pid != null && !ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        if (stale != snapshot.stale) snapshot = Snapshot(snapshot.path, snapshot.doc, snapshot.error, stale)
        return snapshot
    }

    fun entry(id: String): Entry? = current().doc?.servers?.firstOrNull { it.id == id }
}
