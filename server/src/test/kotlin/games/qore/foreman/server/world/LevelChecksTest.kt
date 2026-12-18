package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The plain geometry of the level design checks: reach, stairs, obstruction, embedded, clutter, surface. */
class LevelChecksTest {
    // ---- Reach ------------------------------------------------------------------------------------------------------

    /** A graph of spots from a height map ('.' none, a digit the floor), linked like Walk does: steps of 0.6 walked, 1 jumped, drops any. */
    private fun graph(vararg rows: String, flags: (Int, Int) -> Int = { _, _ -> 0 }): Reach.Graph {
        val g = Reach.Graph()
        val h = HashMap<Pair<Int, Int>, Int>()
        rows.forEachIndexed { z, row -> row.forEachIndexed { x, c -> if (c.isDigit()) h[x to z] = c.digitToInt() } }
        for ((p, y) in h) g.set(g.node(p.first, y, p.second), y.toDouble(), flags(p.first, p.second))
        for ((p, y) in h) for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
            val t = h[p.first + dx to p.second + dz] ?: continue
            val a = g.node(p.first, y, p.second)
            val b = g.node(p.first + dx, t, p.second + dz)
            when {
                t - y <= 0 -> g.edge(a, b, if (y - t > 3) Reach.FALL else Reach.WALK)
                t - y == 1 -> g.edge(a, b, Reach.JUMP)
            }
        }
        return g.finish()
    }

    @Test
    fun aTerraceTwoBlocksUpIsUnreachableWithItsStep() {
        val g = graph("0000", "0022", "0022")
        val r = Reach.sweep(g, listOf(g.find(0, 0, 0)!!))
        assertEquals(1, r.unreachable.size)
        assertEquals(4, r.unreachable[0].size)
        val issues = Reach.issues(r)
        assertEquals(1, issues.size, issues.joinToString { it.text })
        assertTrue(issues[0].text.contains("a step of 2.0 up"), issues[0].text)
        assertEquals(Checks.Severity.ERROR, issues[0].severity)
    }

    @Test
    fun stairsInAnUnreachablePlaceAreAnError() {
        val g = graph("000", "022", flags = { x, _ -> if (x == 1) Reach.STAIRS else 0 })
        val issues = Reach.issues(Reach.sweep(g, listOf(g.find(0, 0, 0)!!)))
        assertTrue(issues.single().text.contains("stair step"), issues.single().text)
    }

    @Test
    fun aPitTwoDeepIsATrapAndADropOfFourIsNotWalked() {
        // A 1-block hole 2 deep in a floor at 2: dropped into, never left
        val g = graph("222", "202", "222")
        val r = Reach.sweep(g, listOf(g.find(0, 2, 0)!!))
        assertEquals(1, r.traps.size)
        assertTrue(Reach.issues(r).single().text.contains("the lowest way out is 2.0 up"))
        // A ledge 4 above the floor: the floor below isn't reached with drops of 3 at most, but is with 4
        val ledge = graph("4", "0")
        assertFalse(Reach.sweep(ledge, listOf(ledge.find(0, 4, 0)!!)).reached[ledge.find(0, 0, 1)!!])
        assertTrue(Reach.sweep(ledge, listOf(ledge.find(0, 4, 0)!!), maxDrop = 4.0).reached[ledge.find(0, 0, 1)!!])
    }

    @Test
    fun aPlatformReachedOnlyByAJump() {
        val g = graph("0000", "0011", "0011")
        val r = Reach.sweep(g, listOf(g.find(0, 0, 0)!!))
        assertTrue(r.unreachable.isEmpty())
        assertEquals(4, r.jumpOnly.single().size)
        assertEquals("stairs", Reach.issues(r).single().check)
    }

    @Test
    fun roofsFarAboveTheFloorAreLeftOut() {
        val g = graph("00000", "00999", "00999")
        val counts = Reach.Counts()
        assertTrue(Reach.issues(Reach.sweep(g, listOf(g.find(0, 0, 0)!!)), counts = counts).isEmpty())
        assertEquals(1, counts.tops)
    }

    // ---- Stairs -----------------------------------------------------------------------------------------------------

    /** Floors per column (feet y = floor), walls as cells, everything reached unless listed. */
    private class Site(val floors: Map<Pair<Int, Int>, List<Int>>, val walls: Set<BlockVector3> = emptySet(), val unreached: Set<Pair<Int, Int>> = emptySet()) : StairChecks.Site {
        override fun spots(x: Int, z: Int) = floors[x to z].orEmpty().map { StairChecks.Spot(it, it.toDouble(), (x to z) !in unreached) }
        override fun wall(x: Int, y: Int, z: Int) = BlockVector3.at(x, y, z) in walls
        override fun support(x: Int, y: Int, z: Int) = floors[x to z]?.contains(y) == true || BlockVector3.at(x, y - 1, z) in walls
    }

    /** A flight climbing east from x = 1 at y = 0 ([steps] stairs), the floor at y 0 west of it. */
    private fun flight(steps: Int) = (0 until steps).map { StairChecks.Stair(1 + it, it, 0, 1, 0) }

    private fun floorsOf(flight: List<StairChecks.Stair>) = flight.associate { (it.x to it.z) to listOf(it.y + 1) }

    @Test
    fun stairsClimbingIntoAWall() {
        val stairs = flight(3)
        val floors = floorsOf(stairs) + ((0 to 0) to listOf(0))
        val walls = (0..4).map { BlockVector3.at(4, it, 0) }.toSet()
        val found = StairChecks.check(Site(floors, walls), stairs)
        assertTrue(found.single().text.contains("climb into a wall"), found.single().text)
        // With a landing at the top, fine
        assertTrue(StairChecks.check(Site(floors + ((4 to 0) to listOf(3))), stairs).isEmpty())
    }

    @Test
    fun windingStairsAndAStepDownAside() {
        // North 3 steps, then a turn east onto the next stairs, up to a landing
        val north = (0 until 3).map { StairChecks.Stair(0, it, 3 - it, 0, -1) }
        val east = (0 until 3).map { StairChecks.Stair(it, 3 + it, 0, 1, 0) }
        val floors = floorsOf(north + east) + ((0 to 4) to listOf(0)) + ((3 to 0) to listOf(6))
        assertTrue(StairChecks.check(Site(floors), north + east).isEmpty())
        // Into a wall with a floor a step lower beside the top: a warning
        val stairs = flight(3)
        val found = StairChecks.check(Site(floorsOf(stairs) + ((0 to 0) to listOf(0)) + ((3 to 1) to listOf(2)), (0..4).map { BlockVector3.at(4, it, 0) }.toSet()), stairs)
        assertFalse(found.single().error)
        assertTrue(found.single().text.contains("step down sideways"), found.single().text)
    }

    @Test
    fun stairsWhoseFirstStepIsTooHigh() {
        // The flight starts at y 2 over a floor at y 0 in front of it
        val stairs = (0 until 3).map { StairChecks.Stair(1 + it, 2 + it, 0, 1, 0) }
        val floors = floorsOf(stairs) + ((0 to 0) to listOf(0)) + ((4 to 0) to listOf(5))
        val found = StairChecks.check(Site(floors, unreached = stairs.map { it.x to it.z }.toSet() + (4 to 0)), stairs)
        assertTrue(found.single().text.contains("nobody can reach them: the first step starts 2.0 above the floor"), found.single().text)
    }

    @Test
    fun stairsFromALandingNobodyReaches() {
        // The flight starts from a landing 2 above the reached floor west of it, nothing joins them
        val stairs = (0 until 3).map { StairChecks.Stair(1 + it, 2 + it, 0, 1, 0) }
        val floors = floorsOf(stairs) + ((0 to 0) to listOf(2)) + ((-1 to 0) to listOf(0)) + ((4 to 0) to listOf(5))
        val found = StairChecks.check(Site(floors, unreached = stairs.map { it.x to it.z }.toSet() + (0 to 0) + (4 to 0)), stairs)
        assertTrue(found.single().text.contains("their landing at [0, 2, 0] is 2.0 above the floor players reach at [-1, 0, 0]"), found.single().text)
    }

    @Test
    fun stairsEndingInMidAirAndRoofsNobodyReaches() {
        val stairs = flight(3)
        val floors = floorsOf(stairs) + ((0 to 0) to listOf(0)) + ((4 to 0) to listOf(0))
        assertTrue(StairChecks.check(Site(floors), stairs).single().text.contains("end in mid-air"))
        // A roof: stairs nobody reaches, far above any floor
        val roof = (0 until 3).map { StairChecks.Stair(1 + it, 8 + it, 0, 1, 0) }
        assertTrue(StairChecks.check(Site(floorsOf(roof) + ((0 to 0) to listOf(0)), unreached = roof.map { it.x to it.z }.toSet()), roof).isEmpty())
    }

    @Test
    fun aLadderLeadingNowhere() {
        val ladder = StairChecks.Ladder(0, 0, 1, 4, 0, -1)
        val floors = mapOf((0 to 0) to listOf(1, 2, 3, 4))
        assertTrue(StairChecks.check(Site(floors), emptyList(), listOf(ladder)).single().text.contains("leads nowhere"))
        assertTrue(StairChecks.check(Site(floors + ((0 to 1) to listOf(5))), emptyList(), listOf(ladder)).isEmpty())
    }

    // ---- Obstruction ------------------------------------------------------------------------------------------------

    /** A road 3 wide (x 0..2) along z 0..9, a post at [post] (x, z) when given. */
    private class Road(val post: Pair<Int, Int>?, val wide: Int = 3) : Passages.Site {
        override fun level(x: Int, z: Int, floor: Double) = if (x in 0 until wide && z in 0..9 && (x to z) != post) 0.0 else null
        override fun obstacle(x: Int, z: Int, floor: Double) = if ((x to z) == post) "signpost" else null
    }

    private fun spots(site: Road) = (0 until site.wide).flatMap { x -> (0..9).mapNotNull { z -> site.level(x, z, 0.0)?.let { Triple(x, z, it) } } }

    @Test
    fun aSignpostInTheMiddleOfARoad() {
        val road = Road(1 to 5)
        val pinches = Passages.pinches(road, spots(road), 2)
        assertTrue(pinches.isNotEmpty())
        assertTrue(pinches.all { it.obstacles == setOf("signpost") && it.actual == 1 && it.ideal == 3 })
        // At the road's side the way stays 2 wide
        val side = Road(0 to 5)
        assertTrue(Passages.pinches(side, spots(side), 2).isEmpty())
        // In a road 4 wide, a post a block off the side leaves 2 free past it
        val wider = Road(1 to 5, wide = 4)
        assertTrue(Passages.pinches(wider, spots(wider), 2).isEmpty())
        // A 1-wide alley built that way is not furniture's doing
        val alley = Road(null, wide = 1)
        assertTrue(Passages.pinches(alley, spots(alley), 2).isEmpty())
    }

    @Test
    fun aPostInTheRoadButNotARowOfThem() {
        // A road 5 wide (x 0..4): a post at x 2 stands in it, 2 free each side
        val road = object : Passages.Site {
            override fun level(x: Int, z: Int, floor: Double) = if (x in 0..4 && z in 0..9 && !(x == 2 && z % 2 == 1)) 0.0 else null
            override fun obstacle(x: Int, z: Int, floor: Double) = if (x == 2 && z % 2 == 1) "post" else null
        }
        assertEquals(2 to 2, Passages.inWay(road, 2, 1, 0.0, 7))
        // A rope line across a hall (posts every other x at z 1): along it the way stops at the next post, across it the hall is wide
        val line = object : Passages.Site {
            override fun level(x: Int, z: Int, floor: Double) = if (x in 0..9 && z in -8..9 && !(z == 1 && x % 2 == 0)) 0.0 else null
            override fun obstacle(x: Int, z: Int, floor: Double) = if (z == 1 && x % 2 == 0) "post" else null
        }
        assertEquals(null, Passages.inWay(line, 4, 1, 0.0, 7))
    }

    @Test
    fun thinPoleFillsLittleOfItsCell() {
        val pole = listOf(Solid.box(0.44, 0.0, 0.44, 0.56, 1.0, 0.56))
        assertTrue(Passages.cover(pole, 0, 0, 0) < 0.05)
        assertEquals(1.0, Passages.cover(listOf(Solid.box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)), 0, 0, 0), 1e-9)
        // A bench's seat covers much of its cell's plan
        assertTrue(Passages.cover(listOf(Solid.box(0.0, 0.4, 0.2, 1.0, 0.5, 0.8)), 0, 0, 0) >= 0.5)
    }

    @Test
    fun aFurnitureGateIsADoorwayNotAProp() {
        val gate = Furniture.Placed("gate", 0, 64, 0, 0f, "default", listOf(BlockVector3.at(0, 64, 0), BlockVector3.at(0, 65, 0)), true, opens = true)
        val crate = Furniture.Placed("crate", 2, 64, 0, 0f, "default", listOf(BlockVector3.at(2, 64, 0)))
        assertEquals(setOf(Checks.cellKey(0, 64, 0), Checks.cellKey(0, 65, 0)), Furniture.doorways(listOf(gate, crate)))
        assertEquals(setOf(Checks.cellKey(2, 64, 0)), Furniture.props(listOf(gate, crate)))
    }

    // ---- Embedded ---------------------------------------------------------------------------------------------------

    @Test
    fun aBenchSunkIntoAPlanterWall() {
        val bench = listOf(Solid.box(0.1, 0.0, 0.2, 1.9, 0.5, 0.8), Solid.box(0.1, 0.5, 0.6, 1.9, 1.0, 0.8))
        val wall = BlockVector3.at(1, 0, 0) to listOf(Solid.box(1.0, 0.0, -1.0, 2.0, 1.0, 0.0))
        assertEquals(0.0, Embedded.deepest(bench, listOf(wall)).first, 1e-9)
        val planter = BlockVector3.at(1, 0, 0) to listOf(Solid.box(1.0, 0.0, 0.5, 2.0, 1.0, 1.5))
        val (depth, at) = Embedded.deepest(bench, listOf(planter))
        assertEquals(0.3, depth, 1e-9)
        assertEquals(BlockVector3.at(1, 0, 0), at)
    }

    // ---- Clutter ----------------------------------------------------------------------------------------------------

    private fun bench(x: Double, z: Double, yaw: Float, id: String = "bench") =
        Clutter.Piece(Furniture.Placed(id, x.toInt(), 64, z.toInt(), yaw, "default", seat = true, interactive = true, surfaces = setOf("floor")), x, z, true)

    @Test
    fun threeBenchesHeapedAtRandom() {
        val found = Clutter.check(listOf(bench(9.5, 52.5, -119f), bench(11.5, 50.5, -122f), bench(15.5, 52.5, -108f, "bench_oak")))
        assertEquals(1, found.size, found.joinToString { it.text })
        assertTrue(found.single().error && found.single().text.startsWith("3 "), found.single().text)
    }

    @Test
    fun rowsPairsRingsAndGridsArePatterns() {
        // A row facing south
        assertTrue(Clutter.check(listOf(bench(0.5, 0.5, 180f), bench(3.5, 0.5, 180f), bench(6.5, 0.5, 180f))).isEmpty())
        // Facing each other, back to back
        assertTrue(Clutter.check(listOf(bench(0.5, 0.5, 180f), bench(0.5, 3.5, 0f))).isEmpty())
        assertTrue(Clutter.check(listOf(bench(0.5, 0.5, 0f), bench(0.5, 2.5, 180f))).isEmpty())
        // Four around a fountain
        assertTrue(Clutter.check(listOf(bench(0.5, -2.5, 180f), bench(3.5, 0.5, 270f), bench(0.5, 3.5, 0f), bench(-2.5, 0.5, 90f))).isEmpty())
        // A cafe terrace: tables turned alike, staggered
        assertTrue(Clutter.check(listOf(bench(21.5, 44.5, 180f, "cafe_table"), bench(23.5, 47.5, 180f, "cafe_table"))).isEmpty())
        // Rows of seats in a hall, one behind the other
        assertTrue(Clutter.check(listOf(bench(0.5, 0.5, 0f), bench(0.5, 2.5, 0f), bench(0.5, 4.5, 0f))).isEmpty())
        // Different kinds of pieces don't heap
        assertTrue(Clutter.check(listOf(bench(9.5, 52.5, -119f), bench(11.5, 50.5, -122f, "lamp"))).isEmpty())
    }

    @Test
    fun placedTwice() {
        val found = Clutter.check(listOf(bench(0.5, 0.5, 0f), bench(0.6, 0.5, 0f)))
        assertTrue(found.single().text.contains("placed twice"))
    }

    @Test
    fun familiesOfIds() {
        assertTrue(Clutter.family("street_signpost", "street_signpost_park"))
        assertTrue(Clutter.family("red_chair", "blue_chair"))
        assertTrue(Clutter.family("ns:park_bench", "bench"))
        assertFalse(Clutter.family("street_bench", "street_lamp_post"))
        assertFalse(Clutter.family("office_chair", "office_desk"))
    }

    @Test
    fun aSeatFacingAWallHasNoLegroom() {
        val chair = Clutter.Piece(Furniture.Placed("chair", 0, 64, 0, 0f, "default", seat = true, seatOffsets = listOf(doubleArrayOf(0.0, 0.4, 0.0))), 0.5, 0.5, true)
        val found = Clutter.check(listOf(chair), blocked = { x, _, z -> if (x == 0 && z == -1) "stone_bricks" else null })
        assertTrue(found.single().text.contains("no room for the sitter's legs"))
    }

    // ---- Facing: a seat beside its table -----------------------------------------------------------------------------

    @Test
    fun aCafeSetWithItsChairsFacingTheStreet() {
        // One piece 3 wide: chairs at x -1 and +1 facing north (its front), the table top in the middle
        val set = Furniture.Placed("cafe_table", 0, 64, 0, 0f, "default", listOf(BlockVector3.at(0, 64, 0)), true, seat = true,
            surfaces = setOf("floor"), seatOffsets = listOf(doubleArrayOf(-1.0, 0.45, 0.0), doubleArrayOf(1.0, 0.45, 0.0)))
        val world = object : Facing.World { override fun full(x: Int, y: Int, z: Int) = y == 63 }
        fun looks(top: DoubleArray) = object : Facing.Looks {
            override fun top(f: Furniture.Placed) = 1.0
            override fun tops(f: Furniture.Placed) = listOf(top)
        }
        val beside = Facing.check(world, listOf(set), looks(doubleArrayOf(0.15, 0.15, 0.85, 0.85, 64.8)))
        assertTrue(beside.single().text.contains("looks north while its table is to its east") && beside.single().text.contains("own model"), beside.single().text)
        // Its table in front of the chairs: fine
        assertTrue(Facing.check(world, listOf(set), looks(doubleArrayOf(-1.5, -0.9, 1.5, -0.1, 64.8))).isEmpty())
    }

    // ---- Surface ----------------------------------------------------------------------------------------------------

    /** Grass terraces (y 0 west of x 8, y 3 east), stone tops in [stone] columns and stone on the terrace's face. */
    private class Hill(val stone: Set<Pair<Int, Int>>, val grassFace: Boolean = false) : Surfaces.Site {
        override fun top(x: Int, z: Int) = if (x !in 0..15 || z !in 0..15) null else if (x < 8) 0 else 3
        override fun block(x: Int, y: Int, z: Int) = when {
            y == top(x, z) && (x to z) in stone -> "stone"
            y == top(x, z) -> "grass_block"
            grassFace -> "grass_block"
            else -> "stone"
        }
        override fun natural(id: String) = true
    }

    private val preset = Surfaces.natural({ it == "grass_block" }, { it == "stone" })

    @Test
    fun rockOnFlatTopsAmongGrass() {
        val found = Surfaces.check(Hill(setOf(2 to 2, 3 to 2, 2 to 3)), 0, 0, 15, 15, preset, { it == "grass_block" })
        assertEquals(3, found.single().count)
        assertTrue(found.single().text.startsWith("rock bared on flat ground"))
        // A stone face under the terrace's edge is fine
        assertTrue(Surfaces.check(Hill(emptySet()), 0, 0, 15, 15, preset, { it == "grass_block" }).isEmpty())
    }

    @Test
    fun grassOnAVerticalFace() {
        val found = Surfaces.check(Hill(emptySet(), grassFace = true), 0, 0, 15, 15, preset, { it == "grass_block" })
        assertTrue(found.isNotEmpty() && found.all { it.rule == "grass on a vertical face" })
        assertEquals(32, found.sumOf { it.count })
    }
}
