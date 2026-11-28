package games.qore.foreman.server.world

import com.google.gson.JsonParser
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ItemDefinitionTest {
    private fun read(text: String) = ItemDefinition.read(JsonParser.parseString(text).asJsonObject)

    /** Where a part's local transformation puts the origin. */
    private fun offset(p: ItemDefinition.Part) = p.local?.transformPosition(Vector3d()) ?: Vector3d()

    /** Two cells side by side, each a range_dispatch on its float (0: nothing) and a shadow on its flag. */
    private val grid = read("""{"type": "minecraft:composite", "models": ${(0..1).joinToString(",", "[", "]") { cell(it) }}}""")

    private fun cell(i: Int) = """
        {"type": "minecraft:composite",
         "transformation": {"translation": [$i, 0, 0], "left_rotation": [0, 0, 0, 1], "scale": [1, 1, 1], "right_rotation": [0, 0, 0, 1]},
         "models": [
           {"type": "minecraft:range_dispatch", "property": "minecraft:custom_model_data", "index": $i,
            "entries": [
              {"threshold": 2, "model": {"type": "minecraft:model", "model": "test:tile/b"}},
              {"threshold": 1, "model": {"type": "minecraft:model", "model": "test:tile/a"}},
              {"threshold": 3, "model": {"type": "minecraft:empty"}}
            ],
            "fallback": {"type": "minecraft:empty"}},
           {"type": "minecraft:condition", "property": "minecraft:custom_model_data", "index": $i,
            "on_true": {"type": "minecraft:model", "model": "test:tile/shadow"},
            "on_false": {"type": "minecraft:empty"}}
         ]}
    """

    @Test
    fun compositeOfRanges() {
        val parts = grid.pick(ModelData(floats = listOf(1f, 2f), flags = listOf(false, true)))
        assertEquals(listOf("test:tile/a", "test:tile/b", "test:tile/shadow"), parts.map { it.id })
        assertEquals(listOf(0.0, 1.0, 1.0), parts.map { offset(it).x })
    }

    @Test
    fun valuesPickTheirEntry() {
        assertEquals(listOf("test:tile/b"), grid.pick(ModelData(floats = listOf(0f, 2.5f))).map { it.id })
        // Past the last threshold with a model, below the first one, missing: nothing.
        assertTrue(grid.pick(ModelData(floats = listOf(3f, -1f))).isEmpty())
        assertTrue(grid.pick(ModelData.NONE).isEmpty())
        assertTrue(grid.shows)
    }

    @Test
    fun samePartsSameNumbers() {
        val a = grid.pick(ModelData(floats = listOf(1f, 1f)))
        val b = grid.pick(ModelData(floats = listOf(1.5f, 1.2f)))
        assertEquals(a.map { it.number }, b.map { it.number })
        assertFalse(a[0].number == a[1].number)
    }

    @Test
    fun otherPropertiesShowTheirDefault() {
        val definition = read(
            """
            {"type": "minecraft:select", "property": "minecraft:display_context",
             "cases": [{"when": ["gui", "ground"], "model": {"type": "minecraft:model", "model": "test:icon"}}],
             "fallback": {"type": "minecraft:condition", "property": "minecraft:using_item",
               "on_true": {"type": "minecraft:model", "model": "test:used"}, "on_false": {"type": "minecraft:empty"}}}
            """,
        )
        // The fallback; its condition's on_false shows nothing, so its on_true.
        assertEquals(listOf("test:used"), definition.pick(ModelData.NONE).map { it.id })
    }

    @Test
    fun selectOnStrings() {
        val definition = read(
            """
            {"type": "minecraft:select", "property": "minecraft:custom_model_data", "index": 1,
             "cases": [{"when": "red", "model": {"type": "minecraft:model", "model": "test:red"}}],
             "fallback": {"type": "minecraft:model", "model": "test:plain"}}
            """,
        )
        assertEquals(listOf("test:red"), definition.pick(ModelData(strings = listOf("blue", "red"))).map { it.id })
        assertEquals(listOf("test:plain"), definition.pick(ModelData(strings = listOf("red"))).map { it.id })
    }
}
