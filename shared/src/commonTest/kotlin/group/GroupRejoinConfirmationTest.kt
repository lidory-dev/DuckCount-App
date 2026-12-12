package group

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val CREATOR = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val MALLORY = "44444444-4444-4444-4444-444444444444"

/** Who may confirm a group rejoined after a log-out, see [confirmersOf]. */
class GroupRejoinConfirmationTest {

    /** Anybody trusted but whoever signed the GroupInfo, who could have made the group up alone. */
    @Test
    fun `any trusted member but the signer confirms`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(CREATOR, BOB, CAROL),
            signerUuid = BOB,
            recorded = setOf(CREATOR, BOB),
            pinned = setOf(CAROL),
            removed = emptySet(),
            creatorUuid = CREATOR,
        )

        assertEquals(setOf(CREATOR, CAROL), confirmers)
    }

    /** The creator is in the group for as long as it exists: what they sign gives them nothing more. */
    @Test
    fun `the creator confirms a GroupInfo they signed`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(CREATOR, BOB, CAROL),
            signerUuid = CREATOR,
            recorded = setOf(CREATOR, BOB, CAROL),
            pinned = emptySet(),
            removed = emptySet(),
            creatorUuid = CREATOR,
        )

        assertEquals(setOf(CREATOR, BOB, CAROL), confirmers)
    }

    /** With one other member, nobody else could ever confirm it. */
    @Test
    fun `the one other member confirms a two-person group they signed`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(BOB),
            signerUuid = BOB,
            recorded = setOf(BOB),
            pinned = emptySet(),
            removed = emptySet(),
            creatorUuid = null,
        )

        assertEquals(setOf(BOB), confirmers)
    }

    /** A contact the server lists as the one other member of a group they were never in. */
    @Test
    fun `a contact never recorded in the group does not confirm it alone`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(MALLORY),
            signerUuid = MALLORY,
            recorded = emptySet(),
            pinned = setOf(MALLORY),
            removed = emptySet(),
            creatorUuid = CREATOR,
        )

        assertTrue(confirmers.isEmpty())
    }

    /** Nobody this device has no reason to trust, and nobody it saw removed. */
    @Test
    fun `members neither trusted nor still in confirm nothing`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(CREATOR, BOB, CAROL, MALLORY),
            signerUuid = CREATOR,
            recorded = setOf(CREATOR, BOB, CAROL),
            pinned = emptySet(),
            removed = setOf(CAROL),
            creatorUuid = CREATOR,
        )

        assertEquals(setOf(CREATOR, BOB), confirmers)
    }

    /** A signer who is not the creator, in a group of more than two, never confirms it. */
    @Test
    fun `a member signing confirms nothing with others in the group`() {
        val confirmers = confirmersOf(
            treeMembers = setOf(CREATOR, BOB),
            signerUuid = BOB,
            recorded = setOf(BOB),
            pinned = emptySet(),
            removed = emptySet(),
            creatorUuid = CREATOR,
        )

        assertTrue(confirmers.isEmpty())
    }

    @Test
    fun `hearing from one of the confirmers confirms the group`() {
        val confirmation = rejoinConfirmationOf(groupUuid = "g", confirmerUuids = setOf(CREATOR, CAROL))

        assertTrue(confirmation.isConfirmedBy(setOf(BOB, CAROL)))
        assertFalse(confirmation.isConfirmedBy(setOf(BOB)))
        assertFalse(rejoinConfirmationOf(groupUuid = "g", confirmerUuids = emptySet()).isConfirmedBy(setOf("")))
    }
}
