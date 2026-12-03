package games.qore.foreman.server.world

import com.sk89q.worldedit.math.BlockVector3
import games.qore.foreman.server.mcp.Call
import games.qore.foreman.server.mcp.Caller
import games.qore.foreman.server.mcp.ToolError
import games.qore.foreman.server.tools.EditTools
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID

/** Undo histories per actor and the changes that stop an undo. [Edits] is shared: each test uses its own names and world. */
class HistoryTest {
    private val u = UUID.randomUUID().toString().take(8)

    /** A world equal only to itself, named [name]. */
    private fun world(name: String = "w$u"): World = Proxy.newProxyInstance(World::class.java.classLoader, arrayOf(World::class.java)) { proxy, m, a ->
        when (m.name) {
            "getName", "toString" -> name
            "equals" -> proxy === a?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            else -> null
        }
    } as World

    private fun box(x1: Int, y1: Int, z1: Int, x2: Int, y2: Int, z2: Int) = Box(BlockVector3.at(x1, y1, z1), BlockVector3.at(x2, y2, z2))

    /** A change recorded in [call]'s history (the author's own without one), which touched [box]. */
    private fun recorded(world: World, box: Box, call: Call? = null, author: Caller = Caller.CONSOLE, label: String = "edit") =
        Change(label, world, author, call).also { it.touch(box); Edits.record(it) }

    @Test
    fun actorsHaveTheirOwnHistories() {
        val w = world()
        val a = Call("a-$u")
        val b = Call(session = "client#$u")
        val alex = Caller(UUID.randomUUID(), "Alex$u")
        val a1 = recorded(w, box(0, 0, 0, 1, 1, 1), a)
        val b1 = recorded(w, box(0, 0, 0, 1, 1, 1), b)
        val a2 = recorded(w, box(0, 0, 0, 1, 1, 1), a)
        val alex1 = recorded(w, box(0, 0, 0, 1, 1, 1), author = alex)

        assertEquals(listOf(a2, a1), Edits.of(History(Caller.CONSOLE, "a-$u")))
        assertEquals(listOf(a2, a1), Edits.of(History(Caller.CONSOLE, "A-$u".uppercase())), "an actor's name in any case")
        assertEquals(listOf(b1), Edits.of(History(Caller.CONSOLE, "client#$u")))
        assertEquals(listOf(alex1), Edits.of(History(alex)))
        assertEquals("console/a-$u", a1.history.name)

        assertEquals(History(Caller.CONSOLE, "a-$u"), Edits.history("console/a-$u"))
        assertEquals(History(Caller.CONSOLE, "client#$u"), Edits.history("client#$u"), "an actor by its name alone")
        assertEquals(History(alex), Edits.history("alex$u"))
        assertTrue("console/a-$u" in Edits.names())
    }

    @Test
    fun aPlayerHasTheirAgentsHistories() {
        val w = world()
        val alex = Caller(UUID.randomUUID(), "Alex$u")
        val steve = Caller(UUID.randomUUID(), "Steve$u")
        recorded(w, box(0, 0, 0, 1, 1, 1), author = alex)
        recorded(w, box(0, 0, 0, 1, 1, 1), Call("roof-$u"), author = alex)
        recorded(w, box(9, 0, 0, 9, 1, 1), Call("roof-$u"), author = steve)
        val roof = History(alex, "roof-$u")

        assertEquals(setOf(History(alex), roof), Edits.histories(alex).toSet())
        assertEquals(roof, Edits.history("roof-$u", alex), "an agent by its name alone: the player's, not another's")
        assertEquals(roof, Edits.history("alex$u/ROOF-$u", alex))
        assertNull(Edits.history("steve$u/roof-$u", alex))

        // Theirs to read and undo without foreman.admin; another player's with it only.
        val viewer = History(alex)
        assertEquals(roof, EditTools.named(viewer, false, "roof-$u"))
        assertEquals(viewer, EditTools.named(History(alex, "roof-$u"), false, "alex$u"))
        assertThrows(ToolError::class.java) { EditTools.named(viewer, false, "steve$u/roof-$u") }
        assertEquals(History(steve, "roof-$u"), EditTools.named(viewer, true, "steve$u/roof-$u"))
        assertNull(EditTools.named(viewer, false, "alex$u/painter"))
    }

    @Test
    fun theHistoriesKeepTheirLimits() {
        val before = Edits.limits
        try {
            Edits.limits = Edits.Limits(perHistory = 3, changes = 5, blocks = 1000, snapshotBlocks = 100)
            val w = world()
            val a = (1..4).map { recorded(w, box(it, 0, 0, it, 0, 0), Call("cap-a-$u")) }
            val b = (1..3).map { recorded(w, box(it, 9, 0, it, 9, 0), Call("cap-b-$u")) }
            // Its own oldest past 3, then anyone's oldest past 5 in all.
            assertEquals(listOf(a[3], a[2]), Edits.of(History(Caller.CONSOLE, "cap-a-$u")))
            assertEquals(b.reversed(), Edits.of(History(Caller.CONSOLE, "cap-b-$u")))
            assertEquals(5, Edits.recent.size)

            // Blocks changed and snapshot blocks: the oldest leave, never the change being recorded.
            val big = (1..2).map { n -> Change("big $n", w, Caller.CONSOLE, Call("cap-c-$u")).also { it.blocks = 600; it.touch(box(0, 0, 0, 0, 0, 0)); Edits.record(it) } }
            assertEquals(listOf(big[1]), Edits.of(History(Caller.CONSOLE, "cap-c-$u")))
            val shot = Change("snapshot", w, Caller.CONSOLE, Call("cap-d-$u")).also { it.snapshotBlocks = 500; Edits.record(it) }
            assertEquals(listOf(shot), Edits.recent)

            Edits.drop(History(Caller.CONSOLE, "cap-d-$u"))
            assertTrue(Edits.recent.isEmpty())
        } finally {
            Edits.limits = before
        }
    }

    @Test
    fun aCallKnowsTheStepsItRecorded() {
        val w = world()
        val call = Call("joiner-$u")
        val first = recorded(w, box(0, 0, 0, 0, 0, 0), call)
        val second = recorded(w, box(5, 0, 0, 5, 0, 0), call)
        assertEquals(listOf(first.id, second.id), call.recorded.toList())
        assertTrue(first.id in 1 until second.id)

        // Joined, the first holds the second: one step, one id, found by either.
        Edits.join(listOf(first, second), "both")
        assertEquals(listOf(first.id), call.recorded.toList())
        assertSame(first, Edits.find(second.id))
        assertSame(first, Edits.find(first.id))
        assertEquals(listOf(first), Edits.of(History(Caller.CONSOLE, "joiner-$u")))
        assertNull(Edits.find(Long.MAX_VALUE))
    }

    @Test
    fun anotherActorsLaterOverlapStopsAPlainUndo() {
        val w = world()
        val mine = Call("builder-$u")
        val theirs = Call("painter-$u")
        val roof = recorded(w, box(0, 10, 0, 10, 12, 10), mine)
        val trim = recorded(w, box(5, 12, 5, 6, 12, 6), theirs)
        recorded(w, box(100, 0, 100, 101, 1, 101), theirs)
        recorded(world("elsewhere$u"), box(0, 10, 0, 10, 12, 10), theirs)
        val mineAgain = recorded(w, box(0, 12, 0, 1, 12, 1), mine)

        // Same token (the console's), another actor: their work counts, the history's own later changes don't.
        assertEquals(listOf(trim), Edits.blockers(roof) { it.history != roof.history })
        assertEquals(emptyList<Change>(), Edits.blockers(mineAgain) { it.history != mineAgain.history })
    }

    @Test
    fun undoByIdIsStoppedByAnyLaterOverlap() {
        val w = world()
        val mine = Call("walls-$u")
        val before = recorded(w, box(0, 0, 0, 3, 3, 3), mine)
        val walls = recorded(w, box(0, 0, 0, 10, 4, 10), mine)
        val door = recorded(w, box(4, 0, 0, 5, 2, 0), mine)
        val far = recorded(w, box(50, 0, 50, 51, 1, 51), Call("other-$u"))

        // By id, the agent's own later change stops it too; earlier ones and others elsewhere don't.
        assertEquals(listOf(door), Edits.blockers(walls) { true })
        assertEquals(listOf(walls), Edits.blockers(before) { true })
        assertEquals(emptyList<Change>(), Edits.blockers(far) { true })
    }

    @Test
    fun aLaterChangeOverALinkedPartStopsTheStep() {
        val w = world()
        val call = Call("linker-$u")
        val here = Change("here", w, Caller.CONSOLE, call).also { it.touch(box(0, 0, 0, 1, 1, 1)) }
        val there = Change("there", w, Caller.CONSOLE, call).also { it.touch(box(40, 0, 0, 41, 1, 1)) }
        Edits.record(here)
        Edits.record(there)
        val step = Edits.join(listOf(here, there), "two places")!!
        val over = recorded(w, box(40, 1, 1, 40, 1, 1), Call("later-$u"))
        assertEquals(listOf(over), Edits.blockers(step) { it.history != step.history })
    }
}
