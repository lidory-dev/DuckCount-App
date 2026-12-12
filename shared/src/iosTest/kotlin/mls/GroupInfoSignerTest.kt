package mls

import kotlinx.coroutines.runBlocking
import uniffi.lib_duckcount.MlsClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val GROUP = "99999999-9999-4999-8999-999999999999"
private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val DAVE = "44444444-4444-4444-4444-444444444444"

/**
 * Whom [groupInfoSignerOf] reads as the signer of GroupInfos the library itself exports, see
 * [rejoinGroupInfoIn], from a group Alice created with Bob, Carol and Dave.
 */
class GroupInfoSignerTest {

    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = InMemoryMlsStore())
    private val bob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 2 }, store = InMemoryMlsStore())
    private val carol = MlsClient(userUuid = CAROL, secret = ByteArray(32) { 3 }, store = InMemoryMlsStore())
    private val dave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 4 }, store = InMemoryMlsStore())

    private val creation = alice.createGroup(
        groupUuid = GROUP,
        invitees = listOf(bob.inviteeKeyPackage(), carol.inviteeKeyPackage(), dave.inviteeKeyPackage()),
        welcomePayload = null,
    )

    private val bobGroupId = bob.joinGroup(
        welcome = creation.welcome,
        expectedGroupUuid = GROUP,
        expectedMembers = listOf(ALICE, CAROL, DAVE),
        pinMembers = false,
    ).mlsGroupId

    private val daveGroupId = dave.joinGroup(
        welcome = creation.welcome,
        expectedGroupUuid = GROUP,
        expectedMembers = listOf(ALICE, BOB, CAROL),
        pinMembers = false,
    ).mlsGroupId

    @Test
    fun `the signer is the member who exported it`() = runBlocking<Unit> {
        assertEquals(ALICE, groupInfoSignerOf(alice.rejoinGroupInfoIn(mlsGroupId = creation.mlsGroupId).groupInfo))
        assertEquals(BOB, groupInfoSignerOf(bob.rejoinGroupInfoIn(mlsGroupId = bobGroupId).groupInfo))
        assertEquals(DAVE, groupInfoSignerOf(dave.rejoinGroupInfoIn(mlsGroupId = daveGroupId).groupInfo))
    }

    /** Carol's leaf blank once Alice removed her, every node past it still read in its place. */
    @Test
    fun `a tree with a blank leaf before the signer's is read past it`() = runBlocking<Unit> {
        val removal = alice.removeMembersFrom(mlsGroupId = creation.mlsGroupId, userUuids = listOf(CAROL))

        alice.applyPendingCommitIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)
        dave.processGroupMessageIn(
            mlsGroupId = daveGroupId,
            message = removal,
            groupUuid = GROUP,
            policy = uniffi.lib_duckcount.CommitPolicy(creatorUuid = ALICE, departedUuids = emptyList()),
        )

        assertEquals(DAVE, groupInfoSignerOf(dave.rejoinGroupInfoIn(mlsGroupId = daveGroupId).groupInfo))
        assertEquals(ALICE, groupInfoSignerOf(alice.rejoinGroupInfoIn(mlsGroupId = creation.mlsGroupId).groupInfo))
    }

    @Test
    fun `anything but a GroupInfo names nobody`() = runBlocking<Unit> {
        assertNull(groupInfoSignerOf(creation.welcome))
        assertNull(groupInfoSignerOf(ByteArray(0)))
        assertNull(groupInfoSignerOf(alice.rejoinGroupInfoIn(mlsGroupId = creation.mlsGroupId).groupInfo.copyOf(40)))
    }
}
