package games.qore.foreman.server.world

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefectsTest {
    /** 10x10 blocks and their ring, ground on the two bottom layers. */
    private fun ground(): DefectGrid {
        val grid = DefectGrid(12, 12, 12)
        for (x in 0 until 12) for (z in 0 until 12) for (y in 0..1) grid[x, y, z] = Defects.GROUND
        return grid
    }

    private fun DefectGrid.fill(xs: IntRange, ys: IntRange, zs: IntRange, c: Byte) {
        for (x in xs) for (y in ys) for (z in zs) this[x, y, z] = c
    }

    @Test
    fun aBlockInMidAirFloats() {
        val grid = ground()
        grid[3, 6, 3] = Defects.SOLID
        // Held by the blocks around the box.
        grid[0, 6, 5] = Defects.SOLID
        grid[1, 6, 5] = Defects.SOLID
        val result = Defects.search(grid)
        assertEquals(1, result.loose.size)
        val l = result.loose.single()
        assertEquals("floating", l.kind)
        assertEquals(grid.index(3, 6, 3), l.first)
        assertTrue(l.fixable)
    }

    @Test
    fun aBlockOnAFlowerFloats() {
        val grid = ground()
        grid[8, 2, 8] = Defects.PLANT
        grid[8, 3, 8] = Defects.SOLID
        val l = Defects.search(grid).loose.single()
        assertEquals(1, l.size)
        assertEquals(grid.index(8, 3, 8), l.first)
    }

    @Test
    fun aCrownWithoutTrunkIsFloatingLeaves() {
        val grid = ground()
        grid.fill(9..10, 8..9, 2..3, Defects.LEAVES)
        // A whole tree next to it: trunk on the ground, crown on the trunk.
        grid.fill(6..6, 2..5, 6..6, Defects.LOG_Y)
        grid.fill(5..7, 6..7, 5..7, Defects.LEAVES)
        val result = Defects.search(grid)
        val l = result.loose.single()
        assertEquals("floating_leaves", l.kind)
        assertEquals(8, l.size)
        assertTrue(l.leafy && l.fixable)
        val tree = result.trees.single { it.logs > 0 }
        assertTrue(tree.held)
        assertTrue(tree.feet.isEmpty())
        assertEquals(0, tree.contacts.size)
    }

    @Test
    fun aTreeWithItsTrunkCutHangsOnAWall() {
        val grid = ground()
        grid.fill(2..2, 2..9, 9..9, Defects.SOLID)
        grid.fill(4..4, 5..6, 9..9, Defects.LOG_Y)
        grid.fill(3..5, 7..8, 9..9, Defects.LEAVES)
        val result = Defects.search(grid)
        assertTrue(result.loose.isEmpty())
        val tree = result.trees.single()
        assertTrue(tree.held)
        val foot = tree.feet.single()
        assertEquals(grid.index(4, 5, 9), foot.cell)
        assertEquals(3, foot.gap)
        assertEquals(Defects.AIR, foot.onto)
        // Two leaves against the wall.
        assertEquals(4, tree.contacts.size)
        assertEquals(grid.index(2, 7, 9), tree.contacts[1])
    }

    @Test
    fun aFloatingTreeIsACutTree() {
        val grid = ground()
        grid.fill(5..5, 5..7, 5..5, Defects.LOG_Y)
        grid.fill(4..6, 8..9, 4..6, Defects.LEAVES)
        val result = Defects.search(grid)
        val l = result.loose.single()
        assertEquals("cut_trees", l.kind)
        assertFalse(l.fixable)
        assertFalse(result.trees.single().held)
    }

    @Test
    fun branchesAndLeavesHoldByACorner() {
        val grid = ground()
        grid.fill(5..5, 2..6, 5..5, Defects.LOG_Y)
        // A diagonal branch, and a leaf touching its end by a corner only.
        grid[6, 7, 6] = Defects.LOG
        grid[7, 8, 7] = Defects.LOG
        grid[8, 9, 8] = Defects.LEAVES
        val result = Defects.search(grid)
        assertTrue(result.loose.isEmpty())
        assertTrue(result.trees.single().feet.isEmpty())
    }

    @Test
    fun barriersHoldOnlyWhatStandsOnThem() {
        val grid = ground()
        // A slab on a column of barriers (collision cells), and leaves beside a barrier wall.
        grid.fill(3..3, 2..3, 3..3, Defects.INVISIBLE)
        grid[3, 4, 3] = Defects.SOLID
        grid.fill(7..7, 2..8, 7..7, Defects.INVISIBLE)
        grid[8, 6, 7] = Defects.LEAVES
        val l = Defects.search(grid).loose.single()
        assertEquals("floating_leaves", l.kind)
        assertEquals(grid.index(8, 6, 7), l.first)
    }
}
