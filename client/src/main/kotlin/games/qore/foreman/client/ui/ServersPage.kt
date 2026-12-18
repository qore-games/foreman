package games.qore.foreman.client.ui

import games.qore.foreman.client.config.Config
import games.qore.foreman.client.regions.PickList
import games.qore.foreman.client.servers.ServerDirectory
import games.qore.foreman.client.servers.ServerJoin
import games.qore.foreman.client.ui.kit.Confirm
import games.qore.foreman.client.ui.kit.Popover
import games.qore.foreman.client.ui.kit.Style
import games.qore.foreman.client.ui.kit.Theme
import games.qore.foreman.client.ui.kit.Ui
import net.minecraft.client.gui.screens.Screen

/**
 * The hub's Servers page: the [ServerDirectory]'s servers by state (running first) or under their groups, those the
 * hub's search matches, each with its state, players and what it is, Join (Start & join when it's stopped and the list can start it), and a menu of what
 * the list takes for it (Start, Restart, Stop, Rebuild, which asks first). The server the player is on is outlined.
 */
object ServersPage {
    private const val ROW = 30
    private const val HEAD = 14
    private val VIEWS = listOf("By state", "By group")
    /** The state sections, in order; servers in no known state go last. */
    private val STATES = listOf("running" to "Running", "starting" to "Starting", "stopping" to "Stopping", "crashed" to "Crashed", "stopped" to "Stopped")

    /** A section's heading: its title and how many servers it holds. */
    private class Heading(val title: String, val count: Int)

    /** Draws it, the servers [query] matches; [open] shows a pop-over over the hub (a server's menu, a question). */
    fun draw(ui: Ui, x: Int, y0: Int, w: Int, h: Int, query: String, parent: Screen?, open: (Popover) -> Unit) {
        val snapshot = ServerDirectory.current()
        if (snapshot.path == null) {
            ui.paragraph(
                "No server list. A program on this computer (a launcher, a script) can list servers here for you to join " +
                    "and start: it keeps them in a JSON file and starts the game with -D${ServerDirectory.PROPERTY}=<file>, or name " +
                    "the file below. The format is in Foreman's docs (Servers).", x, y0, w,
            )
            return
        }
        val doc = snapshot.doc ?: return run { ui.paragraph(snapshot.error.orEmpty(), x, y0, w, Theme.WARN) }
        val grouped = doc.servers.any { it.group != null }
        val byState = !grouped || Config.settings.servers.view != "group"
        var headW = w
        if (grouped) {
            val switchW = VIEWS.sumOf { ui.font.width(it) + 14 } + VIEWS.size - 1
            ui.segmented(x + w - switchW, y0, VIEWS, if (byState) 0 else 1) { i -> Config.update { servers.view = if (i == 0) "state" else "group" } }
            headW -= switchW + 8
        }
        val source = doc.source ?: "The list"
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        val shown = doc.servers.filter { e -> words.all { word -> searchable(e).any { word in it } } }
        val total = "${doc.servers.size} server${if (doc.servers.size == 1) "" else "s"}"
        val count = if (words.isEmpty()) total else "${shown.size} of $total"
        val head = if (snapshot.stale) "$source isn't running: these states may be old, and it takes no actions" else "$source · $count"
        ui.text(ui.fit(head, headW), x, y0 + 4, if (snapshot.stale) Theme.WARN else Theme.MUTED)
        var y = y0 + 20
        ServerJoin.status?.let { (text, color) -> y += ui.paragraph(text, x, y, w, color) + 4 }
        if (shown.isEmpty()) {
            ui.paragraph(if (doc.servers.isEmpty()) "It lists no servers." else "No server matches \"${query.trim()}\".", x, y, w, Theme.FAINT)
            return
        }
        val controls = doc.control != null && !snapshot.stale
        val items = rows(shown, byState)
        val top = y
        val height = y0 + h - top
        ui.scroll("servers", x, top, w, height) { start ->
            var ry = start
            for (item in items) {
                val size = if (item is Heading) HEAD else ROW
                if (ry + size >= top && ry <= top + height) when (item) {
                    is Heading -> {
                        val title = item.title.uppercase()
                        ui.text(title, x + 2, ry + 4, Theme.FAINT)
                        ui.text(item.count.toString(), x + 8 + ui.font.width(title), ry + 4, Theme.MUTED)
                    }
                    is ServerDirectory.Entry -> row(ui, item, x, ry, w - 6, parent, controls, byState, source, open)
                }
                ry += size
            }
            ry - start
        }
    }

    /** What the search looks in: its id, name, group, state and description, lower case. */
    private fun searchable(e: ServerDirectory.Entry) = listOfNotNull(e.id, e.name, e.group, e.state, e.description).map { it.lowercase() }

    /**
     * The entries under their sections' headings, empty sections left out: by state ([STATES]), or by group in the
     * list's order (the ungrouped last, as Other; no headings when nothing is grouped).
     */
    private fun rows(servers: List<ServerDirectory.Entry>, byState: Boolean): List<Any> {
        val sections = if (byState) {
            val known = STATES.map { it.first }
            STATES.map { (state, title) -> title to servers.filter { it.state == state } } + ("Unknown" to servers.filter { it.state !in known })
        } else {
            if (servers.all { it.group == null }) return servers
            servers.groupBy { it.group.orEmpty() }.entries.sortedBy { it.key.isEmpty() }.map { (group, entries) -> group.ifEmpty { "Other" } to entries }
        }
        return sections.filter { it.second.isNotEmpty() }.flatMap { (title, entries) -> listOf(Heading(title, entries.size)) + entries }
    }

    private fun row(
        ui: Ui, e: ServerDirectory.Entry, x: Int, y: Int, w: Int, parent: Screen?, controls: Boolean, byState: Boolean, source: String,
        open: (Popover) -> Unit,
    ) {
        val here = ServerJoin.here(e)
        val waiting = ServerJoin.pending?.takeIf { it.id == e.id }
        ui.card(x, y, w, ROW - 3, if (ui.hovered(x, y, w, ROW - 3)) Theme.PANEL_HOVER else Theme.PANEL, if (here) Theme.ACCENT else Theme.BORDER)
        var bx = x + w - 6
        fun button(width: Int, label: String, style: Style, enabled: Boolean = true, tooltip: String? = null, run: () -> Unit) {
            bx -= width
            ui.button(bx, y + 5, width, 16, label, style, enabled, tooltip, run)
            bx -= 4
        }
        val join = e.join
        when {
            waiting != null -> button(56, "Cancel", Style.NORMAL, tooltip = "Stop waiting to join it (a start already asked goes on)") { ServerJoin.cancel() }
            here -> {}
            join == null -> button(50, "Join", Style.PRIMARY, false, "The list doesn't say how to join it") {}
            e.running || e.state == "starting" -> {
                val through = ServerJoin.gateway(e)?.takeUnless { it.running }?.let { "\nThrough ${it.label}, which is ${it.state}: it's started first" }.orEmpty()
                button(50, "Join", Style.PRIMARY, tooltip = join.address + (join.then?.let { ", then /$it" } ?: "") + through) { ServerJoin.join(e, parent) }
            }
            e.stopped && controls && "start" in e.actions -> button(84, "Start & join", Style.PRIMARY) { ServerJoin.join(e, parent) }
            else -> button(50, "Join", Style.PRIMARY, false, "It's ${e.state}") {}
        }
        val options = if (controls && waiting == null) menu(e, here) else emptyList()
        if (options.isNotEmpty()) {
            val menuX = x + w - 156
            button(20, "•••", Style.GHOST, tooltip = options.joinToString(", ") { it.label }) {
                open(PickList(menuX, y + 22, 150, options) { action ->
                    if (action != "rebuild") ServerJoin.act(e, action)
                    else {
                        val then = if (e.stopped) "starts" else "restarts"
                        val question = "Rebuild ${e.label}? $source builds it again, then $then it: what it saved (its worlds, its data) may be lost."
                        open(Confirm(x + w - 206, y + 22, question, "Rebuild", Style.DANGER) { ServerJoin.act(e, "rebuild") })
                    }
                })
            }
        }
        val room = bx - x - 12
        ui.text("●", x + 8, y + 4, color(e))
        val label = ui.fit(e.label, room - 14 - if (here) 70 else 0)
        ui.text(label, x + 20, y + 4, Theme.TEXT)
        if (here) ui.chip(x + 24 + ui.font.width(label), y + 2, "you're here", Theme.ACCENT)
        val state = when (waiting?.phase) {
            ServerJoin.Phase.STARTING -> ServerJoin.gateway(e)?.takeIf { e.running }?.let { "starting ${it.label}, you'll join it then" } ?: "starting, you'll join it then"
            ServerJoin.Phase.CONNECTING, ServerJoin.Phase.LANDING -> "joining…"
            null -> e.state.takeUnless { byState }
        }
        val players = e.players?.let { n -> "$n${e.maxPlayers?.let { "/$it" }.orEmpty()} player${if (n == 1 && e.maxPlayers == null) "" else "s"}" }
        val details = listOfNotNull(state, e.group.takeIf { byState }, players, e.description).joinToString(" · ")
        ui.text(ui.fit(details, room - 8), x + 20, y + 15, if (waiting != null) Theme.WARN else Theme.FAINT)
    }

    /** What the list takes for it now, as menu rows. */
    private fun menu(e: ServerDirectory.Entry, here: Boolean): List<PickList.Option> {
        val onIt = if (here) " (you're on it)" else ""
        return listOfNotNull(
            PickList.Option("start", "Start", tooltip = "Start it without joining").takeIf { "start" in e.actions },
            PickList.Option("restart", "Restart", tooltip = "Restart it$onIt").takeIf { "restart" in e.actions },
            PickList.Option("stop", "Stop", tooltip = "Stop it$onIt").takeIf { "stop" in e.actions },
            PickList.Option("rebuild", if (e.stopped) "Rebuild and start" else "Rebuild and restart", color = Theme.ERROR, tooltip = "Build it again, then ${if (e.stopped) "start" else "restart"} it (asks first)")
                .takeIf { "rebuild" in e.actions },
        )
    }

    private fun color(e: ServerDirectory.Entry) = when (e.state) {
        "running" -> Theme.OK
        "starting", "stopping" -> Theme.WARN
        "crashed" -> Theme.ERROR
        "stopped" -> Theme.FAINT
        else -> Theme.MUTED
    }
}
