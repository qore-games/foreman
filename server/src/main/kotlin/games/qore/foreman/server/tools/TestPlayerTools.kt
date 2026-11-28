package games.qore.foreman.server.tools

import games.qore.foreman.api.ForemanTool
import games.qore.foreman.server.Foreman
import games.qore.foreman.server.admin.TestPlayers
import games.qore.foreman.server.mcp.Args
import games.qore.foreman.server.mcp.Tool
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.mcp.ToolResult
import games.qore.foreman.server.mcp.schema
import org.bukkit.Bukkit
import org.bukkit.GameMode

/** [ForemanTool.TEST_PLAYERS]: test players registered, elevated and demoted, set up ([TestPlayers]). Needs foreman.admin: it can give every permission. */
object TestPlayerTools {
    private val SETUP_ARGS = listOf("gamemode", "fly", "safe", "world", "at")

    fun all(plugin: Foreman) = listOf(
        Tool(
            ForemanTool.TEST_PLAYERS,
            "Test players: names (test clients, bots) let through the whitelist and plain players otherwise, to test what " +
                "a real player can and can't do. `add` registers them (`elevated: true`: every permission at once), " +
                "`elevate` gives registered ones every permission (for a command a plain player can't run, a setup " +
                "step), `demote` takes it back, `remove` unregisters them, `list` (the default) says who is and who's " +
                "online. A setup is put on them at every join and respawn, so a client is ready without setup calls: " +
                "`gamemode`, `fly`, `safe` (no damage nor hunger, the void sends them back to their start, no death " +
                "screen), `world` + `at` (where they start); give it with `add`, or `setup` to change registered ones " +
                "(those online get it at once). Names added without one take the server's test-players.defaults. " +
                "They count only from this machine unless the server allows otherwise.",
            schema {
                enum("action", listOf("list", "add", "remove", "elevate", "demote", "setup"), "What to do (default list)", required = false)
                strings("names", "Player names, for add, remove, elevate, demote and setup", required = false)
                bool("elevated", "add: with every permission at once (default: the server's test-players.defaults, else plain)", required = false)
                enum("gamemode", GameMode.entries.map { it.name.lowercase() }, "add/setup: the game mode they're put in at every join and respawn", required = false)
                bool("fly", "add/setup: allowed to fly, and flying, at every join", required = false)
                bool("safe", "add/setup: no damage nor hunger, caught before the void kills them (back to their start), respawned at once", required = false)
                string("world", "add/setup: the world they start in (its spawn without `at`)", required = false)
                array("at", com.google.gson.JsonObject().apply { addProperty("type", "number") }, "add/setup: [x, y, z] where they start in `world`", required = false)
            },
        ) { args ->
            ServerTools.admin(args)
            val players = plugin.testPlayers ?: throw ToolError("Test players are off on this server (features.test-players)")
            val names = args.strings("names").map { it.trim() }.filter { it.isNotEmpty() }
            val action = args.string("action", "list")!!
            if (action != "list" && names.isEmpty()) throw ToolError("Give names")
            val done = when (action) {
                "add" -> players.add(names, if (args.has("elevated")) args.bool("elevated", false) else null, setupOf(args))
                "setup" -> players.setup(names, setupOf(args) ?: TestPlayers.Setup())
                "remove" -> players.remove(names)
                "elevate" -> players.elevate(names, true)
                "demote" -> players.elevate(names, false)
                "list" -> emptyList()
                else -> throw ToolError("Unknown action '$action': list, add, remove, elevate, demote or setup")
            }
            val missed = names.filter { n -> done.none { it.equals(n, true) } }
            val head = if (action == "list") "" else "$action: ${done.joinToString().ifEmpty { "nobody" }}" +
                (if (missed.isNotEmpty()) " (not test players: ${missed.joinToString()})" else "") + "\n"
            ToolResult.text(head + describe(players))
        },
    )

    /** The setup the arguments give, or null when they give none of its parts. */
    private fun setupOf(args: Args): TestPlayers.Setup? {
        if (SETUP_ARGS.none(args::has)) return null
        val world = args.string("world", null)
        if (world != null && Bukkit.getWorld(world) == null) throw ToolError("No world '$world' is loaded")
        val at = if (args.has("at")) args.point("at").toList() else null
        if (at != null && world == null) throw ToolError("`at` needs `world`")
        return TestPlayers.Setup(
            args.string("gamemode", null)?.let { g -> GameMode.entries.firstOrNull { it.name.equals(g, true) } ?: throw ToolError("Unknown game mode '$g'") },
            args.bool("fly", false),
            args.bool("safe", false),
            world,
            at,
        )
    }

    /** Who is a test player, online or not, plain or elevated, their setup, and whether the whitelist is on. */
    fun describe(players: TestPlayers): String {
        val list = players.list()
        if (list.isEmpty()) return "No test players." + if (Bukkit.hasWhitelist()) " The whitelist is on." else ""
        return "${list.size} test player(s)" + (if (Bukkit.hasWhitelist()) ", let through the whitelist" else "") + ":\n" + list.joinToString("\n") { e ->
            val online = Bukkit.getPlayerExact(e.name)
            "  ${e.name}: " + (listOf(if (e.elevated) "elevated" else "plain") + e.setup.describe()).joinToString() + ", " + when {
                online == null -> "offline"
                !players.counts(online) -> "online from another machine: not counted as a test player"
                players.took(online) == false -> "online, but its permissions don't take: the server's permission plugin ignores Bukkit permission attachments"
                else -> "online"
            }
        }
    }
}
