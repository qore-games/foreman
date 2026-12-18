package games.qore.foreman.server.world

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [Checks.overlay]: what a check or a survey sends the mod to draw, which has to fit in one plugin message. */
class OverlayTest {
    private fun issue(check: String, severity: Checks.Severity, weight: Double, x: Int = 0) =
        Checks.Issue(check, severity, x, 64, 0, "$check at $x", weight = weight)

    @Test
    fun aShortReportGoesWholeAndInOrder() {
        val issues = listOf(issue("walk", Checks.Severity.WARNING, 1.0), issue("doors", Checks.Severity.ERROR, 2.0))
        val sent = Checks.overlay(issues)
        assertSame(issues, sent)
    }

    @Test
    fun aSurveyOfAWholeMapIsCappedAtWhatOnePacketTakes() {
        val issues = (1..5000).map { issue("floating", Checks.Severity.WARNING, it.toDouble(), it) }
        val sent = Checks.overlay(issues)
        assertEquals(Checks.OVERLAY_MAX, sent.size)
        // About 110 bytes of JSON each: well under Bukkit's 32766 and the client's 1 MiB.
        assertTrue(sent.size * 160 < 32_766, "${sent.size} findings must fit in one plugin message")
    }

    @Test
    fun errorsAreKeptOverWarningsAndTheHeaviestFirst() {
        val warnings = (1..Checks.OVERLAY_MAX * 2).map { issue("floating", Checks.Severity.WARNING, 100.0, it) }
        val errors = (1..3).map { issue("doors", Checks.Severity.ERROR, it.toDouble(), 10_000 + it) }
        val sent = Checks.overlay(warnings + errors)
        assertEquals(Checks.OVERLAY_MAX, sent.size)
        assertEquals(3, sent.count { it.severity == Checks.Severity.ERROR })
        assertTrue(sent.take(3).all { it.severity == Checks.Severity.ERROR }, "errors come first")
        assertEquals(3.0, sent[0].weight, "the heaviest error first")
    }

    @Test
    fun theCapIsNotReachedByAnOrdinaryCheck() {
        val issues = (1..Checks.OVERLAY_MAX).map { issue("furniture", Checks.Severity.WARNING, 1.0, it) }
        assertEquals(Checks.OVERLAY_MAX, Checks.overlay(issues).size)
    }
}
