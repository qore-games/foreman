package games.qore.foreman.client.servers

import games.qore.foreman.client.ui.HubScreen
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.contents.TranslatableContents

/**
 * A button to the [ServerDirectory]'s servers (the hub's Servers page) on the title screen, beside Multiplayer, and on
 * the Multiplayer screen, top right; only while there is a list to show.
 */
object ServerButtons {
    fun init() {
        ScreenEvents.AFTER_INIT.register { minecraft, screen, width, _ ->
            if (screen !is TitleScreen && screen !is JoinMultiplayerScreen) return@register
            val doc = ServerDirectory.current().doc ?: return@register
            val widgets = Screens.getWidgets(screen)
            val source = doc.source
            val tooltip = Tooltip.create(Component.literal("Servers" + (source?.let { " listed by $it" } ?: "") + " (Foreman)"))
            val open = Button.OnPress { minecraft.gui.setScreen(HubScreen(HubScreen.Section.SERVERS, screen)) }
            val multiplayer = widgets.takeIf { screen is TitleScreen }
                ?.firstOrNull { (it.message.contents as? TranslatableContents)?.key == "menu.multiplayer" }
            val button = if (multiplayer != null) {
                Button.builder(Component.literal("⇄"), open).bounds(multiplayer.x + multiplayer.width + 4, multiplayer.y, 20, 20)
            } else {
                Button.builder(Component.literal("⇄ Servers"), open).bounds(width - 86, 6, 80, 20)
            }
            widgets.add(button.tooltip(tooltip).build())
        }
    }
}
