package group

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val NOW = 1_800_000_000_000L

/** When the user's leaf in a group is due to be renewed, see [GroupSync.renewLeaves]. */
class LeafRenewalTest {

    @Test
    fun `a renewal is due a period on give or take the jitter`() {
        val period = LEAF_RENEWAL_PERIOD.inWholeMilliseconds
        val jitter = LEAF_RENEWAL_JITTER.inWholeMilliseconds
        val random = Random(seed = 7)

        repeat(1_000) {
            val dueAt = nextLeafRenewalAfter(now = NOW, random = random)

            assertTrue(dueAt in NOW + period - jitter..NOW + period + jitter, "Due at $dueAt.")
        }
    }

    /** Drawn apart, so that groups renewed together do not stay together. */
    @Test
    fun `renewals made at once are drawn apart`() {
        val random = Random(seed = 7)

        assertEquals(100, List(100) { nextLeafRenewalAfter(now = NOW, random = random) }.toSet().size)
    }

    @Test
    fun `a first renewal falls within a period`() {
        val random = Random(seed = 7)

        repeat(1_000) {
            val dueAt = firstLeafRenewalAfter(now = NOW, random = random)

            assertTrue(dueAt in NOW until NOW + LEAF_RENEWAL_PERIOD.inWholeMilliseconds, "Due at $dueAt.")
        }
    }
}
