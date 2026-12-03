package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PartsTest {
    private fun box(x1: Int, y1: Int, z1: Int, x2: Int, y2: Int, z2: Int) = Box.of(BlockVector3.at(x1, y1, z1), BlockVector3.at(x2, y2, z2))

    /** A copy recorded with [box] (its only part) that wrote [blocks]. */
    private fun copy(box: Box, blocks: List<BlockVector3>?) = Instance(
        "a-1", "w", "area:w/a", "w", "a", AreaAssets.origin(box), 0, box, emptyList(), emptyList(), emptyMap(), 0L, "",
        blocks?.let { Written.of(box, it.asSequence()) },
    )

    @Test
    fun whatIsLeftOfABox() {
        val b = box(0, 0, 0, 9, 9, 9)
        assertEquals(listOf(b), b.minus(box(20, 0, 0, 30, 9, 9)))
        assertTrue(b.minus(box(-1, -1, -1, 10, 10, 10)).isEmpty())
        val left = b.minus(box(2, 2, 2, 5, 5, 5))
        assertEquals(1000L - 64, left.sumOf { it.volume })
        assertTrue(left.none { it.intersect(box(2, 2, 2, 5, 5, 5)) != null })
    }

    @Test
    fun aBoxWithinParts() {
        val parts = listOf(box(0, 0, 0, 4, 4, 4), box(5, 0, 0, 9, 4, 4))
        assertTrue(box(2, 1, 1, 7, 3, 3).within(parts))
        assertFalse(box(2, 1, 1, 7, 5, 3).within(parts))
        assertFalse(box(0, 0, 0, 10, 0, 0).within(parts))
    }

    @Test
    fun aCopyNestsByWhatItWrote() {
        // A building's parts leave out a strip under its apron; the copy's box takes it, its blocks don't.
        val parts = listOf(box(0, 5, 0, 35, 22, 17))
        val recorded = box(0, 0, 0, 35, 17, 17)
        val above = listOf(BlockVector3.at(1, 5, 1), BlockVector3.at(30, 17, 16))
        assertFalse(recorded.within(parts))
        assertTrue(copy(recorded, above).nestsIn(parts))
        // It wrote in the strip (its air, or a block there): not nested.
        assertFalse(copy(recorded, above + BlockVector3.at(3, 2, 3)).nestsIn(parts))
        // Without a record of what it wrote, or having written nothing: its box decides.
        assertFalse(copy(recorded, null).nestsIn(parts))
        assertFalse(copy(recorded, emptyList()).nestsIn(parts))
        assertTrue(copy(box(0, 6, 0, 35, 17, 17), null).nestsIn(parts))
        // Far from the parts it never nests.
        assertFalse(copy(box(100, 6, 0, 135, 17, 17), emptyList()).nestsIn(parts))
    }

    @Test
    fun anAssetGivenAnotherBoxKeepsItsOriginOnlyWhereItOverlaps() {
        val old = Area("hut", "w", listOf(box(0, 0, 0, 9, 9, 9)), tags = listOf(AreaAssets.TAG))
        // Trimmed: anchored at its old bottom centre.
        assertEquals(BlockVector3.at(4, 0, 4), AreaAssets.keepOrigin(old, old.copy(boxes = listOf(box(2, 0, 2, 9, 5, 9)))).anchor)
        val anchored = old.copy(anchor = BlockVector3.at(1, 0, 1))
        assertEquals(anchored.anchor, AreaAssets.keepOrigin(anchored, anchored.copy(boxes = listOf(box(0, 0, 0, 5, 5, 5)))).anchor)
        // Another build's box: the old anchor means nothing there, a new one stays.
        val elsewhere = listOf(box(100, 0, 100, 109, 9, 109))
        assertEquals(null, AreaAssets.keepOrigin(anchored, anchored.copy(boxes = elsewhere)).anchor)
        assertEquals(null, AreaAssets.keepOrigin(old, old.copy(boxes = elsewhere)).anchor)
        assertEquals(BlockVector3.at(104, 0, 104), AreaAssets.keepOrigin(anchored, anchored.copy(boxes = elsewhere, anchor = BlockVector3.at(104, 0, 104))).anchor)
    }
}
