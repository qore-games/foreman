package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import org.bukkit.block.BlockFace
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FacingTest {
    /** A floor at y 63 under x and z -10..10, and the full blocks given. */
    private class Room(val walls: Set<BlockVector3> = emptySet()) : Facing.World {
        override fun full(x: Int, y: Int, z: Int) = (y == 63 && x in -10..10 && z in -10..10) || BlockVector3.at(x, y, z) in walls
    }

    private fun wall(z: Int) = (-10..10).flatMap { x -> (64..66).map { y -> BlockVector3.at(x, y, z) } }.toSet()

    private fun piece(id: String, x: Int, z: Int, yaw: Float, cells: List<Pair<Int, Int>> = listOf(0 to 0), seat: Boolean = false,
                      interactive: Boolean = seat, surfaces: Set<String> = setOf("floor"), rotations: Int = 4) =
        Furniture.Placed(id, x, 64, z, yaw, "default", cells.map { (dx, dz) -> BlockVector3.at(x + dx, 64, z + dz) }, interactive,
            surfaces = surfaces, seat = seat, rotations = rotations)

    private fun chair(x: Int, z: Int, yaw: Float, id: String = "chair") = piece(id, x, z, yaw, seat = true)

    /** Chairs, sofas and benches have a back, stools don't; tables and desks are 0.8 high, coffee tables 0.4; desks have a kneehole. */
    private val looks = object : Facing.Looks {
        override fun top(f: Furniture.Placed) = when (f.id) { "coffee_table" -> 0.4; "window" -> 2.0; else -> 0.8 }
        override fun twoFaced(f: Furniture.Placed) = f.id in setOf("chair", "sofa", "desk", "counter")
        override fun kneehole(f: Furniture.Placed) = f.id == "desk"
    }

    private fun check(walls: Set<BlockVector3>, vararg pieces: Furniture.Placed) = Facing.check(Room(walls), pieces.toList(), looks)

    private fun check(vararg pieces: Furniture.Placed) = check(emptySet(), *pieces)

    @Test
    fun aChairTurnedAwayFromItsTable() {
        val table = piece("table", 0, 0, 0f)
        // South of the table, facing south (yaw 180): its back to the table
        val found = check(table, chair(0, 1, 180f))
        assertEquals(listOf("chair"), found.map { it.at.id })
        assertTrue(found.single().text.contains("turns its back to the table") && found.single().text.contains("face north"), found.single().text)
        assertTrue(check(table, chair(0, 1, 0f)).isEmpty(), "facing north, at the table")
        assertTrue(check(table, chair(0, 1, 180f, "stool")).isEmpty(), "a stool has no back to turn")
        assertTrue(check(piece("window", 0, 0, 0f), chair(0, 1, 180f)).isEmpty(), "its back to a window, not a table")
    }

    @Test
    fun aDeskTurningItsBackToItsChair() {
        // A desk two wide (its second cell east when facing north), its chair north of it looking south at it
        val chair = chair(0, -1, 180f)
        val found = check(piece("desk", 0, 0, 180f, cells = listOf(0 to 0, -1 to 0)), chair)
        assertEquals(listOf("desk"), found.map { it.at.id })
        assertTrue(found.single().text.contains("turns its back to the chair at [0, 64, -1]") && found.single().text.contains("face north"), found.single().text)
        assertTrue(check(piece("desk", 0, 0, 0f, cells = listOf(0 to 0, 1 to 0)), chair).isEmpty(), "facing its chair")
        // A counter is sat at from its back (its customers' side is its front): its seller's stool is fine there
        assertTrue(check(piece("counter", 0, 0, 180f, cells = listOf(0 to 0, -1 to 0)), chair).isEmpty())
    }

    @Test
    fun aTeachersDeskTurnedAwayFromItsChairWhileTheClassLooksAtIt() {
        // The teacher's chair north of the desk looking south at it, the desk facing south too; pupils' desks (seats) look
        // north at it from across the room
        val desk = piece("desk", 0, 0, 180f, cells = listOf(0 to 0, -1 to 0))
        val pupil = piece("pupil_desk", 0, 3, 0f, cells = listOf(0 to 0, 1 to 0), seat = true)
        assertEquals(listOf("desk"), check(desk, chair(0, -1, 180f), pupil).map { it.at.id })
        // Turned to its chair, the class looking at its back is fine
        val turned = piece("desk", -1, 0, 0f, cells = listOf(0 to 0, 1 to 0))
        assertTrue(check(turned, chair(0, -1, 180f), pupil).isEmpty())
    }

    @Test
    fun aTableSeatsFaceFromSeveralSidesIsLeftAlone() {
        val table = piece("desk", 0, 0, 0f)
        assertTrue(check(table, chair(0, -1, 180f), chair(0, 1, 0f), chair(1, 0, 270f)).isEmpty())
    }

    @Test
    fun aDeskBehindALowTable() {
        val sofa = piece("sofa", 0, 3, 0f, cells = listOf(-1 to 0, 0 to 0, 1 to 0), seat = true)
        val coffee = piece("coffee_table", 0, 1, 0f)
        assertEquals(listOf("desk"), check(sofa, coffee, piece("desk", 0, 0, 0f)).map { it.at.id })
        assertTrue(check(sofa, coffee, piece("desk", 0, 0, 180f)).isEmpty())
    }

    @Test
    fun aFrontStraightIntoAWall() {
        // A cabinet against the wall at z -3, facing it
        val found = check(wall(-3), piece("cabinet", 0, -2, 0f, interactive = true))
        assertTrue(found.single().text.contains("straight into a wall, its back to the open floor: turn it to face south"), found.single().text)
        assertTrue(check(wall(-3), piece("cabinet", 0, -2, 180f, interactive = true)).isEmpty())
        assertTrue(check(wall(-3), piece("crate", 0, -2, 0f)).isEmpty(), "a crate, the same from all sides, faces nowhere")
    }

    @Test
    fun aSeatFacingAWallABlockAway() {
        val found = check(wall(-3), chair(0, -1, 0f))
        assertTrue(found.single().text.contains("faces a wall a block away"), found.single().text)
        assertTrue(check(wall(-3), chair(0, -1, 0f, "stool")).isEmpty())
    }

    @Test
    fun aUsedPieceWhoseFrontFurnitureBlocks() {
        val found = check(piece("locker", 0, 0, 0f, interactive = true), piece("crate", 0, -1, 0f))
        assertTrue(found.single().text.contains("locker's front (north) is blocked by crate"), found.single().text)
    }

    @Test
    fun wallPiecesAndDiagonalsAreLeftOut() {
        assertTrue(check(wall(-3), piece("sign", 0, -2, 0f, surfaces = setOf("wall"))).isEmpty())
        assertTrue(check(wall(-3), piece("cabinet", 0, -2, 45f, interactive = true, rotations = 8)).isEmpty())
        // A 4-step piece given a diagonal yaw faces the side it rounds to: -45 is north, into the wall
        assertEquals(1, check(wall(-3), piece("cabinet", 0, -2, -45f, interactive = true)).size)
    }

    private fun box(x0: Double, y0: Double, z0: Double, x1: Double, y1: Double, z1: Double) =
        doubleArrayOf(x0 / 16, y0 / 16, z0 / 16) to doubleArrayOf(x1 / 16, y1 / 16, z1 / 16)

    /** A desk facing north: two pedestals, a top, a drawer, the modesty panel at the back (high z) closing the kneehole. */
    private val desk = listOf(box(0.0, 12.0, 0.0, 32.0, 13.0, 16.0), box(1.0, 0.0, 1.0, 11.0, 12.0, 15.0), box(21.0, 0.0, 1.0, 31.0, 12.0, 15.0),
        box(11.0, 10.0, 1.5, 21.0, 12.0, 13.0), box(11.0, 2.0, 13.0, 21.0, 10.0, 14.0))

    @Test
    fun aDeskHasAKneeholeOnItsFrontATableNothing() {
        assertTrue(Facing.twoFaced(desk, BlockFace.NORTH))
        assertTrue(Facing.kneehole(desk, BlockFace.NORTH, 0.0))
        assertFalse(Facing.kneehole(desk, BlockFace.SOUTH, 0.0), "turned half round, the panel is on its front")
        val table = listOf(box(0.5, 10.5, 0.5, 15.5, 11.5, 15.5), box(2.0, 0.0, 2.0, 3.0, 10.5, 3.0), box(13.0, 0.0, 2.0, 14.0, 10.5, 3.0),
            box(2.0, 0.0, 13.0, 3.0, 10.5, 14.0), box(13.0, 0.0, 13.0, 14.0, 10.5, 14.0))
        assertFalse(Facing.twoFaced(table, BlockFace.NORTH))
        assertFalse(Facing.twoFaced(table, BlockFace.EAST))
        assertFalse(Facing.kneehole(table, BlockFace.NORTH, 0.0))
        // A chair: its back at high z
        val chair = listOf(box(2.5, 7.0, 2.5, 13.5, 8.0, 13.5), box(2.5, 11.0, 13.5, 13.5, 16.5, 14.5), box(3.0, 0.0, 12.75, 4.0, 17.0, 13.75),
            box(12.0, 0.0, 12.75, 13.0, 17.0, 13.75))
        assertTrue(Facing.twoFaced(chair, BlockFace.NORTH))
    }
}
