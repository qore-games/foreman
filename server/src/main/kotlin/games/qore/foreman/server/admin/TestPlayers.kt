package games.qore.foreman.server.admin

import com.destroystokyo.paper.profile.PlayerProfile
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.world.Sync
import io.papermc.paper.ban.BanListType
import io.papermc.paper.connection.PlayerConfigurationConnection
import io.papermc.paper.connection.PlayerLoginConnection
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.FoodLevelChangeEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.permissions.PermissionAttachment
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Test players: names a dev host or an admin registered (test clients, bots). They get through the whitelist like the
 * players on it, and are plain players otherwise, to test what a real player can and can't do; [elevate]d, they have
 * every permission for as long as it lasts (a permission attachment: nothing is written to ops.json). Each has a
 * [Setup] put on them at every join and respawn (a game mode, flight, [Setup.safe], where they start), so a client
 * started for building or looking around is ready at once; new names take the server's `test-players.defaults`.
 * Kept in `test-players.yml`. A name counts from this machine only unless `test-players.local-only` is false: on an
 * offline-mode server anyone may join with it.
 */
class TestPlayers(private val plugin: Foreman) : Listener {
    /**
     * What a test player is put in when they join or respawn: [gamemode] (null: left as it is), [fly] (allowed to fly,
     * and flying), [safe] (no damage nor hunger, caught before the void kills them, respawned at once if they die
     * anyway), [world] and [at] (where they start: null keeps where the server puts them; a world alone, its spawn).
     */
    data class Setup(
        val gamemode: GameMode? = null,
        val fly: Boolean = false,
        val safe: Boolean = false,
        val world: String? = null,
        val at: List<Double>? = null,
    ) {
        fun describe() = listOfNotNull(
            gamemode?.name?.lowercase(), "flying".takeIf { fly }, "safe".takeIf { safe },
            world?.let { w -> "starts in $w" + (at?.joinToString(" ", " at ") { "%.1f".format(it).removeSuffix(".0") } ?: "") },
        )

        companion object {
            fun read(s: ConfigurationSection?) = if (s == null) Setup() else Setup(
                s.getString("gamemode")?.takeIf { it.isNotBlank() }?.let { runCatching { GameMode.valueOf(it.uppercase()) }.getOrNull() },
                s.getBoolean("fly"),
                s.getBoolean("safe"),
                s.getString("world")?.takeIf { it.isNotBlank() },
                s.getDoubleList("at").takeIf { it.size == 3 },
            )
        }
    }

    class Entry(val name: String, var elevated: Boolean, val added: Long, var setup: Setup)

    private val file = File(plugin.dataFolder, "test-players.yml")
    private val entries = ConcurrentHashMap<String, Entry>()
    private val attachments = ConcurrentHashMap<UUID, PermissionAttachment>()
    private val localOnly = plugin.config.getBoolean("test-players.local-only", true)
    /** What an elevated test player gets besides every registered permission: `*` for plugins that check it literally. */
    private val grant = plugin.config.getStringList("test-players.grant").ifEmpty { listOf("*") }
    /** What a name registered without saying is: `test-players.defaults` (a build server's clients start ready). */
    private val defaultElevated = plugin.config.getBoolean("test-players.defaults.elevated", false)
    private val defaultSetup = Setup.read(plugin.config.getConfigurationSection("test-players.defaults"))

    fun start() {
        val yaml = YamlConfiguration.loadConfiguration(file)
        yaml.getConfigurationSection("players")?.getKeys(false)?.forEach { key ->
            val s = yaml.getConfigurationSection("players.$key") ?: return@forEach
            entries[key] = Entry(s.getString("name") ?: key, s.getBoolean("elevated"), s.getLong("added"), Setup.read(s.getConfigurationSection("setup")))
        }
        Bukkit.getPluginManager().registerEvents(this, plugin)
        Bukkit.getOnlinePlayers().forEach(::apply)
    }

    fun stop() {
        HandlerList.unregisterAll(this)
        attachments.keys.toList().forEach { id -> Bukkit.getPlayer(id)?.let(::detach) }
    }

    fun list(): List<Entry> = entries.values.sortedBy { it.name.lowercase() }

    operator fun get(name: String): Entry? = entries[name.lowercase()]

    /**
     * Registers [names]: [elevated] and [setup] when given, else a new name takes the server's defaults and one already
     * registered keeps what it has (a launcher registering its clients doesn't undo an agent's setup). Those online
     * have it at once.
     */
    fun add(names: List<String>, elevated: Boolean?, setup: Setup? = null) = change(names, arrive = setup != null) { name ->
        entries.getOrPut(name.lowercase()) { Entry(name, elevated ?: defaultElevated, System.currentTimeMillis(), setup ?: defaultSetup) }
            .also { e -> elevated?.let { e.elevated = it }; setup?.let { e.setup = it } }
    }

    fun remove(names: List<String>) = change(names) { entries.remove(it.lowercase()) }

    /** Elevates or demotes registered [names]: the names it changed. */
    fun elevate(names: List<String>, on: Boolean) = change(names) { name -> entries[name.lowercase()]?.also { it.elevated = on } }

    /** Gives registered [names] a new [setup], put on those online at once (moved to its start when it has one). */
    fun setup(names: List<String>, setup: Setup) = change(names, arrive = true) { name -> entries[name.lowercase()]?.also { it.setup = setup } }

    /** Applies [edit] to each name, saves, and updates the players online (on the server thread): the names it applied to. */
    private fun change(names: List<String>, arrive: Boolean = false, edit: (String) -> Entry?): List<String> {
        val done = names.filter { edit(it) != null }
        save()
        Sync.main {
            names.mapNotNull { Bukkit.getPlayerExact(it) }.forEach { p ->
                apply(p)
                if (arrive) arrive(p, move = true)
            }
        }
        return done
    }

    /**
     * Whether [player]'s elevation took: false when the server's permission plugin answers from its own data only and
     * ignores Bukkit's permission attachments (null: not elevated).
     */
    fun took(player: Player): Boolean? = if (attachments.containsKey(player.uniqueId)) player.hasPermission(grant.first()) else null

    /** Whether [player] is a test player now: registered, and from this machine when only local ones count. */
    fun counts(player: Player) = get(player.name) != null && local(player.address?.address)

    private fun local(address: InetAddress?) = !localOnly || address?.isLoopbackAddress == true

    /** [player]'s setup while they count as a test player. */
    private fun setupOf(player: Player): Setup? = get(player.name)?.setup?.takeIf { counts(player) }

    /** Lets a registered test player through the whitelist, and only the whitelist (a ban still holds). */
    @EventHandler
    fun onValidate(event: PlayerConnectionValidateLoginEvent) {
        if (event.isAllowed || !Bukkit.hasWhitelist()) return
        val connection = event.connection
        val profile: PlayerProfile = when (connection) {
            is PlayerLoginConnection -> connection.authenticatedProfile ?: connection.unsafeProfile
            is PlayerConfigurationConnection -> connection.profile
            else -> null
        } ?: return
        val name = profile.name ?: return
        if (get(name) == null || !local(connection.clientAddress?.address)) return
        if (Bukkit.getWhitelistedPlayers().any { it.name.equals(name, true) }) return
        if (Bukkit.getBanList(BanListType.PROFILE).isBanned(profile)) return
        if (connection.clientAddress?.address?.let { Bukkit.getBanList(BanListType.IP).isBanned(it) } == true) return
        event.allow()
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        apply(event.player)
        if (counts(event.player)) Bukkit.getScheduler().runTask(plugin, Runnable { arrive(event.player, move = true) })
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        attachments.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onRespawn(event: PlayerRespawnEvent) {
        val setup = setupOf(event.player) ?: return
        start(setup)?.let { event.respawnLocation = it }
        Bukkit.getScheduler().runTask(plugin, Runnable { arrive(event.player, move = false) })
    }

    /** A safe test player takes no damage; the void, which would kill them anyway, sends them back to their start. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        val setup = setupOf(player)?.takeIf { it.safe } ?: return
        event.isCancelled = true
        if (event.cause == EntityDamageEvent.DamageCause.VOID) {
            player.fallDistance = 0f
            player.teleportAsync(start(setup)?.takeIf { it.world == player.world } ?: player.world.spawnLocation)
        }
    }

    @EventHandler(ignoreCancelled = true)
    fun onHunger(event: FoodLevelChangeEvent) {
        val player = event.entity as? Player ?: return
        if (setupOf(player)?.safe == true && event.foodLevel < player.foodLevel) event.isCancelled = true
    }

    /** A safe test player killed anyway (a kill command) skips the death screen. */
    @EventHandler
    fun onDeath(event: PlayerDeathEvent) {
        if (setupOf(event.player)?.safe != true) return
        Bukkit.getScheduler().runTask(plugin, Runnable { if (event.player.isDead) event.player.spigot().respawn() })
    }

    /** Where [setup] starts: its world's [Setup.at], or that world's spawn; null when it names no loaded world. */
    private fun start(setup: Setup): Location? {
        val world = setup.world?.let { Bukkit.getWorld(it) } ?: return null
        val at = setup.at ?: return world.spawnLocation
        return Location(world, at[0], at[1], at[2])
    }

    /** Puts [player] in their setup: game mode, flight, and (with [move]) at its start. */
    private fun arrive(player: Player, move: Boolean) {
        if (!player.isOnline) return
        val setup = setupOf(player) ?: return
        setup.gamemode?.let { if (player.gameMode != it) player.gameMode = it }
        if (setup.fly) {
            player.allowFlight = true
            player.isFlying = true
        }
        if (setup.safe) {
            player.fallDistance = 0f
            player.foodLevel = 20
        }
        if (move) start(setup)?.let { player.teleportAsync(it) }
    }

    /** Gives [player] every permission while they're an elevated test player, takes it back otherwise. */
    private fun apply(player: Player) {
        val elevated = counts(player) && get(player.name)?.elevated == true
        if (elevated == attachments.containsKey(player.uniqueId)) return
        if (!elevated) return detach(player)
        val attachment = player.addAttachment(plugin)
        (Bukkit.getPluginManager().permissions.map { it.name } + grant).forEach { attachment.setPermission(it, true) }
        attachments[player.uniqueId] = attachment
        player.updateCommands()
        plugin.bridge?.permissionsChanged(player)
    }

    private fun detach(player: Player) {
        attachments.remove(player.uniqueId)?.let { runCatching { player.removeAttachment(it) } }
        player.updateCommands()
        plugin.bridge?.permissionsChanged(player)
    }

    private fun save() {
        val yaml = YamlConfiguration()
        entries.forEach { (key, e) ->
            yaml.set("players.$key.name", e.name)
            yaml.set("players.$key.elevated", e.elevated)
            yaml.set("players.$key.added", e.added)
            val s = e.setup
            if (s != Setup()) {
                s.gamemode?.let { yaml.set("players.$key.setup.gamemode", it.name.lowercase()) }
                if (s.fly) yaml.set("players.$key.setup.fly", true)
                if (s.safe) yaml.set("players.$key.setup.safe", true)
                s.world?.let { yaml.set("players.$key.setup.world", it) }
                s.at?.let { yaml.set("players.$key.setup.at", it) }
            }
        }
        runCatching { yaml.save(file) }.onFailure { plugin.logger.warning("Could not save ${file.name}: $it") }
    }
}
