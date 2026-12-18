package games.qore.foreman.client.ui.kit

import net.minecraft.network.chat.Component

/** Asks before something that wants it, below [x], [y]: [question], then [label] (runs [yes]) or Cancel. */
class Confirm(private val x: Int, private val y: Int, private val question: String, private val label: String, private val style: Style, private val yes: () -> Unit) : Popover {
    override fun draw(ui: Ui, screenW: Int, screenH: Int, close: () -> Unit) {
        ui.backdrop(screenW, screenH, close)
        val w = 200
        val lines = ui.font.split(Component.literal(question), w - 16).size
        val h = lines * 10 + 40
        val left = x.coerceAtMost(screenW - w - 10).coerceAtLeast(10)
        val top = y.coerceAtMost(screenH - h - 10).coerceAtLeast(10)
        ui.card(left, top, w, h, Theme.PANEL, Theme.ACCENT_DARK)
        ui.paragraph(question, left + 8, top + 8, w - 16, Theme.TEXT)
        val bw = (w - 20) / 2
        ui.button(left + 8, top + h - 24, bw, 16, label, if (style == Style.DANGER) Style.DANGER else Style.PRIMARY) {
            close()
            yes()
        }
        ui.button(left + 12 + bw, top + h - 24, bw, 16, "Cancel", Style.GHOST) { close() }
    }
}
