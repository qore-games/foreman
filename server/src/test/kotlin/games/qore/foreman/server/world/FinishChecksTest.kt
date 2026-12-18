package games.qore.foreman.server.world

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FinishChecksTest {
    @Test
    fun narrowFeetCountOnlyOverTheirOwnFloor() {
        val column = Solid.box(0.05, -1.0, 0.05, 0.95, 2.0, 0.95)
        val corner = Solid.box(0.0625, 0.0, 0.0625, 0.125, 0.25, 0.125)
        val next = Solid.box(1.0625, 0.0, 0.0625, 1.125, 0.25, 0.125)
        assertEquals(0.0, FinishChecks.footHeight(listOf(corner), column, 0.25))
        assertEquals(0.25, FinishChecks.footHeight(listOf(next), column, 0.25))
    }

    @Test
    fun aViceDoesNotSupportTheOtherEndOfABench() {
        val worktop = Solid.box(0.0, 0.7, 0.0, 2.0, 0.8125, 1.0)
        val vice = Solid.box(1.3, 0.8125, 0.1, 1.9, 1.2, 0.4)
        val box = Solid.box(0.2, 1.0, 0.2, 0.7, 1.5, 0.7)
        assertEquals(0.8125, FinishChecks.supportTop(listOf(box), listOf(worktop, vice)))
        assertNull(FinishChecks.supportTop(listOf(box), listOf(vice)))
    }

    @Test
    fun aFittingCanCoverAPosterWithoutIntersectingItsPlane() {
        val lamp = Solid.box(-0.35, 66.0, 10.01, 0.15, 66.5, 10.4)
        assertEquals(0.25, FinishChecks.covered(false, 10.0, -1.0, 1.0, 65.0, 67.0, lamp), 1e-8)
        assertEquals(0.0, FinishChecks.covered(false, 9.0, -1.0, 1.0, 65.0, 67.0, lamp))
        assertEquals(0.0, FinishChecks.covered(true, 0.15, 10.4, 12.0, 65.0, 67.0, lamp))
    }
}
