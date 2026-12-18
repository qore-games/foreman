package games.qore.foreman.server.world

import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SceneChecksTest {
    /** A board 2 wide, 1.5 high and 0.1 thick on a wall along x, its left edge at [x]. */
    private fun board(key: String, x: Double, what: String = "example:board") =
        Scene.Piece(key, Scene.Kind.DISPLAY, what, "display $what at $x", listOf(Solid.box(x, 65.0, 10.0, x + 2.0, 66.5, 10.1)))

    private fun duplicates(vararg pieces: Scene.Piece) = ArrayList<Checks.Issue>().also { SceneChecks.duplicates(pieces.toList(), it) }

    @Test
    fun aCopyAtTheSameSpot() {
        val found = duplicates(board("a", 0.0), board("b", 0.05))
        assertEquals(1, found.size)
        assertEquals(Checks.Severity.ERROR, found[0].severity)
    }

    @Test
    fun theSameBoardTwiceSideBySide() {
        val found = duplicates(board("a", 0.0), board("b", 2.6))
        assertEquals(1, found.size)
        assertTrue("side by side" in found[0].text)
    }

    @Test
    fun rowsTilesAndOtherBoardsAreNot() {
        // Three in a row are a pattern, two laid edge to edge one surface, two different boards two things.
        assertTrue(duplicates(board("a", 0.0), board("b", 2.5), board("c", 5.0)).isEmpty())
        assertTrue(duplicates(board("a", 0.0), board("b", 2.0)).isEmpty())
        assertTrue(duplicates(board("a", 0.0), board("b", 2.6, "example:other")).isEmpty())
    }

    @Test
    fun raysMeetBoxesAndPlanes() {
        val box = RaySolid(Solid.box(0.0, 0.0, 5.0, 1.0, 1.0, 6.0))
        assertEquals(5.0, box.hit(Vector3d(0.5, 0.5, 0.0), Vector3d(0.0, 0.0, 1.0), 100.0)!!, 1e-9)
        assertNull(box.hit(Vector3d(2.5, 0.5, 0.0), Vector3d(0.0, 0.0, 1.0), 100.0))
        // A sign: no thickness at all.
        val plane = RaySolid(Solid.box(0.0, 0.0, 3.0, 1.0, 1.0, 3.0))
        assertNotNull(plane.hit(Vector3d(0.5, 0.5, 0.0), Vector3d(0.0, 0.0, 1.0), 100.0))
    }

    @Test
    fun bearingsAndTurns() {
        assertEquals(0.0, Sight.bearing(0.0, -1.0), 1e-9)
        assertEquals(90.0, Sight.bearing(1.0, 0.0), 1e-9)
        assertEquals(180.0, Sight.yawBearing(0.0), 1e-9)
        assertEquals(-20.0, Sight.turn(350.0, 10.0), 1e-9)
    }
}
