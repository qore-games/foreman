package games.qore.foreman.server.world

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Which blocks keep their state through turned and mirrored pastes. The turn itself is WorldEdit's, which needs a
 * server's block registry: checked in game.
 */
class CarriersTest {
    @AfterEach
    fun defaults() = Carriers.configure(Carriers.DEFAULTS)

    @Test
    fun carriersByDefault() {
        // A tripwire custom block, whatever its sides and flags.
        assertTrue(Carriers.keeps("minecraft:tripwire[attached=false,disarmed=true,east=true,north=false,powered=false,south=false,west=true]"))
        assertTrue(Carriers.keeps("tripwire"))
        for (b in listOf("note_block", "brown_mushroom_block", "red_mushroom_block", "mushroom_stem", "chorus_plant")) assertTrue(Carriers.keeps(b), b)
        // What builds turn with them.
        for (b in listOf("minecraft:oak_stairs[facing=east,half=bottom,shape=straight]", "tripwire_hook", "oak_fence", "oak_door", "glass_pane"))
            assertFalse(Carriers.keeps(b), b)
    }

    @Test
    fun idsAreNormalized() {
        assertEquals("minecraft:tripwire", Carriers.id(" Tripwire "))
        assertEquals("minecraft:tripwire", Carriers.id("minecraft:tripwire[north=true]"))
        assertEquals("custom:block", Carriers.id("custom:block"))
    }

    @Test
    fun theConfigReplacesTheList() {
        Carriers.configure(listOf("minecraft:tripwire", " ", "BARRIER"))
        assertEquals(setOf("minecraft:tripwire", "minecraft:barrier"), Carriers.ids)
        assertFalse(Carriers.keeps("note_block"))
        Carriers.configure(emptyList())
        assertFalse(Carriers.keeps("tripwire"))
    }
}
