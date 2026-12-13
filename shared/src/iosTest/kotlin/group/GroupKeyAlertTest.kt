package group

import contact.ContactSyncError
import database.data.local.entity.GroupEntity
import database.data.local.entity.GroupKeyAlertEntity
import database.data.local.entity.GroupKeyEntity
import database.data.local.entity.GroupMemberEntity
import database.data.local.entity.GroupMemberSignatureKeyEntity
import database.data.local.entity.MembershipChangeKind
import database.data.local.entity.PendingMembershipChangeEntity
import database.data.local.entity.RejoinConfirmationEntity
import database.data.remote.EncryptedFieldDto
import database.domain.CurrencyCatalog
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import message.ResendsBooked
import mls.InMemoryMlsStore
import mls.addMembersTo
import mls.applyPendingCommitIn
import mls.commitEpochOf
import mls.deleteGroupOf
import mls.encryptApplicationMessage
import mls.holdsGroup
import mls.inviteeKeyPackage
import mls.rejoinGroupInfoIn
import mls.removeMembersFrom
import mls.rosterOf
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.ProcessedMessage
import util.EmptyResult
import util.NetworkError
import util.Result
import vault.MemberProfileBook
import vault.VaultError
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val DAVE = "44444444-4444-4444-4444-444444444444"
private const val MALLORY = "77777777-7777-7777-7777-777777777777"

private const val GROUP = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val OTHER_GROUP = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

/** What the group is created with. */
private val FIELDS = GroupFields(
    title = "Ski trip",
    description = "Chalet and lift passes",
    currency = CurrencyCatalog.defaultCurrency,
)

/**
 * What the members of Alice's group make of a Commit holding a member under another key than the
 * one their device pinned for them, see [GroupKeyAlertEntity]: a key-change alert naming them, the
 * group read no further, and how the user settles it, see [GroupKeyAlerts]: the key read from the
 * tree, or from a GroupInfo another member signed of the epoch the Commit makes, found genuine and
 * pinned anew before the group is rejoined, or found not, the user leaving the group, its creator
 * removing the member, the members who took the Commit replaced rejoining it, see [GroupSync].
 *
 * Alice created the group with Bob and Carol, each of whom pinned her. Where a test pins another
 * key for a member, Mallory's, on a device, that device refuses the Commits holding the member's
 * real one. Every change is built and sent by [GroupMembershipChanger] and [GroupMembershipSender],
 * the rejoins by [GroupRejoiner], every MLS client is the library itself, the database stood in for
 * on each device, and the server by [Server], which holds to one Commit per epoch as the API does,
 * and undoes those the owner replaces.
 */
class GroupKeyAlertTest {

    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = InMemoryMlsStore())
    private val bob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 2 }, store = InMemoryMlsStore())
    private val carol = MlsClient(userUuid = CAROL, secret = ByteArray(32) { 3 }, store = InMemoryMlsStore())
    private val dave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 4 }, store = InMemoryMlsStore())
    private val mallory = MlsClient(userUuid = MALLORY, secret = ByteArray(32) { 7 }, store = InMemoryMlsStore())

    private val creation = alice.createGroup(
        groupUuid = GROUP,
        invitees = listOf(bob.inviteeKeyPackage(), carol.inviteeKeyPackage()),
        welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
    )

    private val firstKey = alice.contentKeyIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

    private val version = FIELDS.sealedAs(creator = alice, groupKey = firstKey, groupUuid = GROUP)

    init {
        alice.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())
        alice.pinIdentity(userUuid = CAROL, signatureKey = carol.signaturePublicKey())
    }

    /** The copies of their keys the server holds for each user, in every group, see [ServerKeyCopies]. */
    private val keyCopyStores = mutableMapOf<String, ServerKeyCopies>()

    private val server = Server(groupUuid = GROUP, version = version, memberUuids = listOf(ALICE, BOB, CAROL))

    /** The server of each group a test has, by its UUID: Alice's group's, and any other a test adds. */
    private val servers = linkedMapOf(GROUP to server)

    private fun keyCopiesOf(userUuid: String) = keyCopyStores.getOrPut(userUuid) { ServerKeyCopies() }

    private val aliceDevice = Device(client = alice, userUuid = ALICE, mlsGroupId = creation.mlsGroupId)
    private val bobDevice = Device(client = bob, userUuid = BOB, mlsGroupId = joined(bob))
    private val carolDevice = Device(client = carol, userUuid = CAROL, mlsGroupId = joined(carol))

    /**
     * Bob's update, held to his leaf, is refused by Alice, who pinned Mallory's key for him: an alert
     * naming him, which fails no pass, and the group read no further than it, nothing written in it.
     */
    @Test
    fun `a Commit refused for a member's key raises an alert naming them and the group is read no further`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()

            val update = server.messagesTo(ALICE).single()

            val pass = aliceDevice.sync()

            assertNull(pass.failure)

            val alert = assertNotNull(aliceDevice.alerts[GROUP])

            assertEquals(BOB, alert.memberUuid)
            assertEquals(FIRST_KEY_GENERATION, alert.epoch)
            assertEquals(update.uuid, alert.messageUuid)
            assertContentEquals(mallory.signaturePublicKey(), alert.pinnedAtAlert)
            assertEquals(FIRST_KEY_GENERATION, aliceDevice.group().keyGeneration)
            assertEquals(FIRST_KEY_GENERATION, alice.rosterOf(mlsGroupId = creation.mlsGroupId).epoch)
            assertTrue(update.uuid in server.messagesTo(ALICE).map { it.uuid })

            // Carol takes it, having pinned nobody for Bob.
            assertNull(carolDevice.sync().failure)
            assertEquals(2L, carolDevice.group().keyGeneration)
            assertTrue(carolDevice.alerts.isEmpty())

            carolDevice.post(text = "after Bob's update")

            // Read no further, again and again, and nothing acknowledged.
            assertNull(aliceDevice.sync().failure)
            assertEquals(2, server.messagesTo(ALICE).size)
            assertEquals(FIRST_KEY_GENERATION, aliceDevice.group().keyGeneration)
            assertEquals(1, aliceDevice.alerts.size)

            assertEquals(
                Result.Error(GroupMembershipError.KeyChanged),
                aliceDevice.remove(userUuid = CAROL),
            )
        }

    /**
     * The key Alice's tree holds for Bob is the one his safety number is made of: the digits his
     * device shows for her under his own key match those hers shows for that key.
     */
    @Test
    fun `the key a member's Commit holds is read from the tree and shows the safety number their device does`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()

            val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

            assertEquals(BOB, found.memberUuid)
            assertEquals(bob.safetyNumberForKey(peerUserUuid = ALICE, peerSignatureKey = alice.signaturePublicKey()), found.safetyNumber)
            assertFalse(found.safetyNumber == alice.safetyNumber(peerUserUuid = BOB))
            assertFalse(found.wasVerified)

            // Nobody was asked for a GroupInfo: the tree held the key.
            assertTrue(server.requested.isEmpty())
        }

    /**
     * Alice found Bob's key genuine: she pins it anew, deletes the group and rejoins it from Carol's
     * GroupInfo of the epoch his update made, which every member takes, and the group reads on, Bob's
     * next update taken.
     */
    @Test
    fun `a key found genuine is pinned anew and the group rejoined which reads on`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()
        carolDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.confirm(safetyNumber = found.safetyNumber))

        assertContentEquals(bob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertEquals(listOf(BOB), aliceDevice.repinned.map { it.first })
        assertContentEquals(mallory.signaturePublicKey(), aliceDevice.vaultRepins.single().second)
        assertTrue(aliceDevice.alerts.isEmpty())
        assertNull(aliceDevice.group().mlsGroupId)
        assertEquals(2L, aliceDevice.floors.read(userUuid = ALICE).getValue(GROUP).minEpoch)
        assertTrue(ALICE in server.requests)

        // Carol publishes the GroupInfo asked for, and Alice rejoins from it.
        carolDevice.sync()
        assertNull(aliceDevice.sync().failure)

        val rejoined = assertNotNull(aliceDevice.group().mlsGroupId)

        assertEquals(3L, aliceDevice.group().keyGeneration)
        assertEquals(3L, alice.rosterOf(mlsGroupId = rejoined).epoch)

        assertNull(carolDevice.sync().failure)
        assertNull(bobDevice.sync().failure)
        assertEquals(3L, carolDevice.group().keyGeneration)
        assertEquals(3L, bobDevice.group().keyGeneration)

        // Confirmed by a member other than the GroupInfo's signer, see RejoinConfirmationEntity.
        bobDevice.post(text = "after Alice's rejoin")
        assertNull(aliceDevice.sync().failure)
        assertTrue(aliceDevice.confirmations.isEmpty())

        bobDevice.renew()

        assertNull(aliceDevice.sync().failure)
        assertTrue(aliceDevice.alerts.isEmpty())
        assertEquals(4L, aliceDevice.group().keyGeneration)
        assertContentEquals(bobDevice.group().groupKey, aliceDevice.group().groupKey)
    }

    /** A confirmation of digits other than those of the key the group holds settles nothing. */
    @Test
    fun `a key whose digits were not the ones compared is not pinned`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        assertEquals(
            Result.Error(KeyAlertError.KeyChanged),
            aliceDevice.confirm(safetyNumber = alice.safetyNumberForKey(peerUserUuid = BOB, peerSignatureKey = mallory.signaturePublicKey())),
        )

        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.alerts[GROUP])
        assertNotNull(aliceDevice.group().mlsGroupId)
    }

    /**
     * Carol pinned Dave's first key, and took Alice's Commits adding him and then removing him: her
     * tree holds him as removed. She refuses the Commit adding him back under his new key, and once
     * she verified it, neither her phone's floor nor her vault holds the rejoin against him any more,
     * and she rejoins the group from the GroupInfo of Bob, whom she pinned and who pins no key for
     * Dave, Dave in it.
     */
    @Test
    fun `a member added back under a key found genuine is held against the rejoin no more`() = runBlocking<Unit> {
        carol.pinInstead(userUuid = DAVE, signatureKey = dave.signaturePublicKey())
        carol.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

        aliceSeatsDave()
        assertNull(carolDevice.sync().failure)
        assertNull(bobDevice.sync().failure)

        aliceRemoves(userUuid = DAVE)
        assertNull(carolDevice.sync().failure)
        assertNull(bobDevice.sync().failure)

        val newDave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 5 }, store = InMemoryMlsStore())

        alice.pinInstead(userUuid = DAVE, signatureKey = newDave.signaturePublicKey())
        bob.clearIdentityPin(userUuid = DAVE)

        aliceSeatsDave(daveClient = newDave)

        assertNull(carolDevice.sync().failure)
        assertEquals(DAVE, carolDevice.alerts[GROUP]?.memberUuid)

        assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
        assertNull(bobDevice.sync().failure)

        val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

        assertEquals(newDave.safetyNumberForKey(peerUserUuid = CAROL, peerSignatureKey = carol.signaturePublicKey()), found.safetyNumber)
        assertEquals(Result.Success(Unit), carolDevice.confirm(safetyNumber = found.safetyNumber))

        assertEquals(listOf(GROUP to DAVE), carolDevice.readmitted)
        assertFalse(DAVE in carolDevice.floors.read(userUuid = CAROL).getValue(GROUP).removedMembers)

        assertNull(carolDevice.sync().failure)

        val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

        assertEquals(setOf(ALICE, BOB, CAROL, DAVE), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())
    }

    /**
     * The vault refuses the pin Alice's confirmation of Bob's key replaces there first: nothing
     * changed, her phone pinning Mallory's key still, and the alert stays, with digits to compare.
     */
    @Test
    fun `a key whose backup could not be updated is not pinned`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        aliceDevice.vaultRefuses = true

        val refused = assertIs<Result.Error<KeyAlertError>>(aliceDevice.confirm(safetyNumber = found.safetyNumber))

        assertIs<KeyAlertError.Contacts>(refused.error)
        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertTrue(aliceDevice.repinned.isEmpty())
        assertNotNull(aliceDevice.alerts[GROUP])
        assertNotNull(aliceDevice.group().mlsGroupId)
        assertEquals(found, aliceDevice.keyToVerify())
    }

    /**
     * Carol pinned Mallory's key for Dave, whom Alice seats: Dave's key is in no tree Carol holds, and
     * is read from a GroupInfo of the epoch Alice's Commit makes, which Bob publishes once Carol asks.
     */
    @Test
    fun `the key of a member a Commit seats is read from a GroupInfo another member signed of its epoch`() =
        runBlocking<Unit> {
            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())

            aliceSeatsDave()

            assertNull(carolDevice.sync().failure)

            val alert = assertNotNull(carolDevice.alerts[GROUP])

            assertEquals(DAVE, alert.memberUuid)

            // Nothing published yet: Carol's device asks for a GroupInfo, and waits.
            assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
            assertTrue(CAROL in server.requests)

            assertNull(bobDevice.sync().failure)
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertTrue(BOB in server.groupInfos)

            val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

            assertEquals(DAVE, found.memberUuid)
            assertEquals(dave.safetyNumberForKey(peerUserUuid = CAROL, peerSignatureKey = carol.signaturePublicKey()), found.safetyNumber)
        }

    /**
     * Carol pinned Dave's key, under which her tree holds him, and Alice's Commit removes him and
     * seats him again under a new key: his key is read not from the tree, which holds the one pinned,
     * but from the GroupInfo of the epoch the Commit makes that Bob, who took it, publishes once
     * asked. Found genuine, it is pinned anew, and Carol rejoins the group, Dave in it under that key.
     */
    @Test
    fun `the key of a member a Commit removes and seats again is read from a GroupInfo of its epoch`() =
        runBlocking<Unit> {
            carol.pinInstead(userUuid = DAVE, signatureKey = dave.signaturePublicKey())
            carol.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

            val welcome = aliceSeatsDave()

            assertNull(bobDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val newDave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 5 }, store = InMemoryMlsStore())

            alice.pinInstead(userUuid = DAVE, signatureKey = newDave.signaturePublicKey())
            bob.clearIdentityPin(userUuid = DAVE)

            aliceSeatsDaveAgain(welcome = welcome, daveClient = newDave)

            assertNull(carolDevice.sync().failure)

            val alert = assertNotNull(carolDevice.alerts[GROUP])
            val carolGroup = checkNotNull(carolDevice.group().mlsGroupId)

            assertEquals(DAVE, alert.memberUuid)
            assertContentEquals(dave.signaturePublicKey(), alert.pinnedAtAlert)
            assertContentEquals(
                dave.signaturePublicKey(),
                carol.rosterOf(mlsGroupId = carolGroup).members.single { it.userUuid == DAVE }.signatureKey,
            )

            assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
            assertTrue(CAROL in server.requests)

            assertNull(bobDevice.sync().failure)
            assertTrue(BOB in server.groupInfos)

            val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

            assertEquals(DAVE, found.memberUuid)
            assertEquals(
                newDave.safetyNumberForKey(peerUserUuid = CAROL, peerSignatureKey = carol.signaturePublicKey()),
                found.safetyNumber,
            )

            assertEquals(Result.Success(Unit), carolDevice.confirm(safetyNumber = found.safetyNumber))

            assertContentEquals(newDave.signaturePublicKey(), carol.pinnedSignatureKey(userUuid = DAVE))
            assertTrue(carolDevice.alerts.isEmpty())
            assertNull(carolDevice.group().mlsGroupId)

            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertContentEquals(
                newDave.signaturePublicKey(),
                carol.rosterOf(mlsGroupId = rejoined).members.single { it.userUuid == DAVE }.signatureKey,
            )
        }

    /** Once the group moved past the epoch the Commit makes, no GroupInfo ties a key to it. */
    @Test
    fun `there is nothing to verify once the group moved past the epoch a seating Commit makes`() = runBlocking<Unit> {
        carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())

        aliceSeatsDave()
        carolDevice.sync()
        bobDevice.sync()
        bobDevice.renew()

        assertEquals(KeyToVerify.NothingToVerify, carolDevice.keyToVerify())
    }

    /**
     * Carol pinned Mallory's key for Dave, whom Alice seats, and the group moved past the epoch that
     * makes: no key can be read. She pins Dave's own key since, through another alert naming him, say,
     * cut short before it dropped this one: finishing this one, with no digits to compare, drops it
     * and books a sync, which reads Alice's Commit again, Dave seated under the key pinned, and Bob's
     * after it, rather than send her away or rejoin the group.
     */
    @Test
    fun `a group moved past a seating Commit reads it again once the member's key was pinned anew since`() =
        runBlocking<Unit> {
            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())
            carol.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

            aliceSeatsDave()
            carolDevice.sync()
            bobDevice.sync()
            bobDevice.renew()

            assertEquals(KeyToVerify.NothingToVerify, carolDevice.keyToVerify())

            carol.pinInstead(userUuid = DAVE, signatureKey = dave.signaturePublicKey())

            val carolGroup = assertNotNull(carolDevice.group().mlsGroupId)
            val booked = carolDevice.resends.seconds.size

            assertEquals(KeyToVerify.Trusted(memberUuid = DAVE), carolDevice.keyToVerify())
            assertEquals(Result.Success(Unit), carolDevice.finish())

            assertTrue(carolDevice.alerts.isEmpty())
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertTrue(carolDevice.readmitted.isEmpty())
            assertTrue(CAROL !in server.requested)
            assertEquals(listOf(0L), carolDevice.resends.seconds.drop(booked))

            assertNull(carolDevice.sync().failure)

            assertTrue(carolDevice.alerts.isEmpty())
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertEquals(3L, carolDevice.group().keyGeneration)
            assertTrue(DAVE in carol.rosterOf(mlsGroupId = carolGroup).memberUuids)
            assertTrue(server.messagesTo(CAROL).isEmpty())
        }

    /**
     * Carol pinned Mallory's key for Dave, whom Alice seats under yet another key, and the group moved
     * past the epoch that makes. Carol pins Dave's own key since, through another alert naming him:
     * finishing this one reads Alice's Commit again, which holds Dave under neither, and raises the
     * alert anew, recording the key pinned now, the group kept. There is nothing to verify then, the
     * pin staying, rather than a rejoin no GroupInfo would let through.
     */
    @Test
    fun `a group moved past a Commit seating a key other than the one pinned since raises the alert anew`() =
        runBlocking<Unit> {
            val impostor = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 5 }, store = InMemoryMlsStore())

            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())
            carol.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

            aliceSeatsDave(daveClient = impostor)
            carolDevice.sync()
            bobDevice.sync()
            bobDevice.renew()

            val seating = assertNotNull(carolDevice.alerts[GROUP]).messageUuid

            carol.pinInstead(userUuid = DAVE, signatureKey = dave.signaturePublicKey())

            val carolGroup = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(KeyToVerify.Trusted(memberUuid = DAVE), carolDevice.keyToVerify())
            assertEquals(Result.Success(Unit), carolDevice.finish())
            assertTrue(CAROL !in server.requested)

            assertNull(carolDevice.sync().failure)

            val alert = assertNotNull(carolDevice.alerts[GROUP])

            assertEquals(seating, alert.messageUuid)
            assertContentEquals(dave.signaturePublicKey(), alert.pinnedAtAlert)
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertEquals(KeyToVerify.NothingToVerify, carolDevice.keyToVerify())
            assertTrue(CAROL !in server.requested)
        }

    /**
     * Carol compared Dave's key, read from a GroupInfo Bob published of the epoch Alice's Commit
     * seating him makes. Before she confirms it, Bob's update takes the group past that epoch, and
     * she pins Dave's key through another alert naming him: confirming this one, no key read any
     * more, settles it as finishing does, the Commit read again, rather than rejoin the group.
     */
    @Test
    fun `a key confirmed once the group moved past and the pin moved has the Commit read again`() =
        runBlocking<Unit> {
            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())
            carol.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

            aliceSeatsDave()
            carolDevice.sync()

            assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
            assertNull(bobDevice.sync().failure)

            val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

            bobDevice.renew()
            carol.pinInstead(userUuid = DAVE, signatureKey = dave.signaturePublicKey())

            val carolGroup = assertNotNull(carolDevice.group().mlsGroupId)
            val requested = server.requested.count { it == CAROL }

            assertEquals(Result.Success(Unit), carolDevice.confirm(safetyNumber = found.safetyNumber))

            assertTrue(carolDevice.alerts.isEmpty())
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertEquals(requested, server.requested.count { it == CAROL })

            assertNull(carolDevice.sync().failure)
            assertEquals(3L, carolDevice.group().keyGeneration)
            assertTrue(DAVE in carol.rosterOf(mlsGroupId = carolGroup).memberUuids)
        }

    /**
     * Alice's confirmation of Bob's key stops once the group's MLS state is deleted, before the group
     * is forgotten: finishing it, with no digits, the pin moved since the alert, has the group rejoined.
     */
    @Test
    fun `a settling cut short once the group's state was deleted is finished without digits`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()
        carolDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        aliceDevice.stopsAsGroupIsForgotten = true

        assertEquals(Result.Error(KeyAlertError.DeviceLocked), aliceDevice.confirm(safetyNumber = found.safetyNumber))
        assertEquals(KeyToVerify.Trusted(memberUuid = BOB), aliceDevice.keyToVerify())
        assertEquals(Result.Success(Unit), aliceDevice.finish())

        assertTrue(aliceDevice.alerts.isEmpty())
        assertNull(aliceDevice.group().mlsGroupId)
        assertTrue(ALICE in server.requests)

        carolDevice.sync()
        assertNull(aliceDevice.sync().failure)
        assertEquals(3L, aliceDevice.group().keyGeneration)
    }

    /** Carol found Bob's key not genuine: the pin stays, and she leaves the group. */
    @Test
    fun `a member who found the key not genuine leaves the group`() = runBlocking<Unit> {
        carol.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        carolDevice.sync()

        assertNotNull(carolDevice.alerts[GROUP])

        assertEquals(Result.Success(Unit), carolDevice.reject())

        assertTrue(carolDevice.group().isLeft)
        assertTrue(carolDevice.alerts.isEmpty())
        assertTrue(GROUP in carolDevice.owedLeaves)
        assertTrue(CAROL !in server.members)
        assertTrue(server.departed.any { it.userUuid == CAROL })
        assertContentEquals(mallory.signaturePublicKey(), carol.pinnedSignatureKey(userUuid = BOB))
    }

    /**
     * Alice found Bob's key not genuine: she removes him with a Commit for the epoch her device stayed
     * in, which the server stores in place of his update. Carol, who took that update, finds Alice's
     * Commit for an epoch her device left and rejoins the group, and reads on with Alice; Bob's device,
     * removed, leaves the group behind.
     */
    @Test
    fun `the creator removes a member whose key they found not genuine and the members who took the reverted Commit rejoin`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            assertEquals(2L, carolDevice.group().keyGeneration)

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            val replacement = server.replacements.single()

            assertEquals(FIRST_KEY_GENERATION, replacement.replacesEpoch)
            assertEquals(listOf(BOB), replacement.removedMemberUuids)
            assertTrue(aliceDevice.alerts.isEmpty())
            assertEquals(2L, aliceDevice.group().keyGeneration)
            assertEquals(listOf(ALICE, CAROL), server.members)
            assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))

            // Carol's device took the update the server reverted: it rejoins.
            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertTrue(carolDevice.keys.keys.all { it <= FIRST_KEY_GENERATION })
            assertTrue(CAROL in server.requests)

            assertNull(aliceDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(3L, carol.rosterOf(mlsGroupId = rejoined).epoch)
            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())

            assertNull(aliceDevice.sync().failure)
            assertEquals(3L, aliceDevice.group().keyGeneration)
            assertContentEquals(aliceDevice.group().groupKey, carolDevice.group().groupKey)

            aliceDevice.post(text = "after Bob's removal")
            assertNull(carolDevice.sync().failure)
            assertTrue(server.messagesTo(CAROL).isEmpty())

            // Bob's device applied his own update, and is told of his removal no other way.
            val bobPass = bobDevice.sync()

            assertTrue(bobDevice.group().isLeft)
            assertEquals(listOf(GROUP), bobPass.removed.map { it.groupUuid })
        }

    /**
     * Alice and Carol both pinned Mallory's key for Bob, and both refuse his update. Alice removes
     * him with a Commit the server stores in its place, reverting his: Carol's device, still in the
     * epoch the update was built in, drops its alert, the Commit it was raised for gone, and reads
     * Alice's, Bob removed.
     */
    @Test
    fun `an alert whose Commit the creator's replacement reverted is dropped and the replacement read`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())
            carol.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            assertNotNull(aliceDevice.alerts[GROUP])
            assertNotNull(carolDevice.alerts[GROUP])

            val carolGroup = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            assertNull(carolDevice.sync().failure)

            assertTrue(carolDevice.alerts.isEmpty())
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertEquals(2L, carolDevice.group().keyGeneration)
            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = carolGroup).memberUuids.toSet())
            assertTrue(server.messagesTo(CAROL).isEmpty())
            assertContentEquals(mallory.signaturePublicKey(), carol.pinnedSignatureKey(userUuid = BOB))

            assertNull(aliceDevice.sync().failure)
            assertContentEquals(aliceDevice.group().groupKey, carolDevice.group().groupKey)
        }

    /**
     * Alice's confirmation of Bob's key stops once the group's MLS state is deleted, before the group
     * is forgotten: confirming again, its key read as one she trusts already, has the group rejoined.
     */
    @Test
    fun `a confirmation cut short once the group's state was deleted is finished`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()
        carolDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        aliceDevice.stopsAsGroupIsForgotten = true

        assertEquals(Result.Error(KeyAlertError.DeviceLocked), aliceDevice.confirm(safetyNumber = found.safetyNumber))

        val heldGroup = assertNotNull(aliceDevice.group().mlsGroupId)

        assertFalse(alice.holdsGroup(mlsGroupId = heldGroup))
        assertNotNull(aliceDevice.alerts[GROUP])

        assertEquals(KeyToVerify.Trusted(memberUuid = BOB), aliceDevice.keyToVerify())
        assertEquals(Result.Success(Unit), aliceDevice.confirm(safetyNumber = found.safetyNumber))

        assertTrue(aliceDevice.alerts.isEmpty())
        assertNull(aliceDevice.group().mlsGroupId)
        assertTrue(ALICE in server.requests)

        carolDevice.sync()
        assertNull(aliceDevice.sync().failure)
        assertEquals(3L, aliceDevice.group().keyGeneration)
    }

    /**
     * Carol's device, which took the update Alice's removal of Bob reverted, stops once it deleted
     * the group's MLS state, before it forgot the branch: the next pass forgets it, the replacement
     * still waiting, and rejoins the group.
     */
    @Test
    fun `a replaced branch whose state was deleted and not forgotten is forgotten by the next pass`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            carolDevice.stopsAsBranchIsForgotten = true

            assertEquals(GroupSyncError.DeviceLocked, carolDevice.sync().failure)

            val heldGroup = assertNotNull(carolDevice.group().mlsGroupId)

            assertFalse(carol.holdsGroup(mlsGroupId = heldGroup))
            assertEquals(2L, carolDevice.group().keyGeneration)

            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertTrue(carolDevice.keys.keys.all { it <= FIRST_KEY_GENERATION })
            assertTrue(CAROL in server.requests)

            assertNull(aliceDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())
        }

    /**
     * Dave joins from Alice's Welcome and, in the same pass, reads Bob's update, which Alice refuses
     * for Bob's key and replaces with his removal: Dave's next pass finds her Commit for the epoch his
     * Welcome let him in at, one his device left by an update it read as it joined, forgets that
     * branch and rejoins the group.
     */
    @Test
    fun `a Commit read as the group was joined and replaced since has the joiner rejoin`() = runBlocking<Unit> {
        dave.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

        val daveDevice = Device(client = dave, userUuid = DAVE, mlsGroupId = null)

        aliceSeatsDave()

        assertNull(bobDevice.sync().failure)

        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()

        val update = server.messagesTo(DAVE).last()

        assertNull(daveDevice.sync().failure)
        assertEquals(3L, daveDevice.group().keyGeneration)
        assertEquals(update.uuid, daveDevice.keys.getValue(3L).commitMessageUuid)

        assertNull(aliceDevice.sync().failure)
        assertNotNull(aliceDevice.alerts[GROUP])
        assertEquals(Result.Success(Unit), aliceDevice.reject())

        assertNull(daveDevice.sync().failure)
        assertNull(daveDevice.group().mlsGroupId)
        assertEquals(2L, daveDevice.group().keyGeneration)
        assertTrue(DAVE in server.requests)

        assertNull(aliceDevice.sync().failure)
        assertNull(daveDevice.sync().failure)

        val rejoined = assertNotNull(daveDevice.group().mlsGroupId)

        assertEquals(setOf(ALICE, CAROL, DAVE), dave.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())
    }

    /**
     * Alice removes Bob with a Commit for the epoch his update was built in, reverting his update
     * and Carol's after it, both of which Carol's device applied: the group is back one epoch past
     * it, below the floor Carol's device holds its rejoin to, the highest epoch it applied. Carol's
     * device keeps its request and waits, a GroupInfo of that epoch not even fetched, and fails
     * nothing, until Alice's device climbs back there, and rejoins from her GroupInfo then.
     */
    @Test
    fun `a member whose floor is above a replacement that reverted two Commits waits for the creator to climb back`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()
            carolDevice.renew()

            assertEquals(3L, carolDevice.group().keyGeneration)

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            assertEquals(2L, server.generation)
            assertEquals(3L, server.catchUpEpoch)

            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(3L, carolDevice.floors.read(userUuid = CAROL).getValue(GROUP).minEpoch)
            assertTrue(CAROL in server.requests)

            // A GroupInfo of the epoch the replacement makes, as a device that has yet to climb back publishes it.
            server.publish(userUuid = ALICE, groupInfo = alice.rejoinGroupInfoIn(mlsGroupId = creation.mlsGroupId).groupInfo)

            repeat(2) {
                assertNull(carolDevice.sync().failure)
                assertNull(carolDevice.group().mlsGroupId)
                assertTrue(CAROL in server.requests)
            }

            assertTrue(server.fetched.none { it.first == CAROL })

            assertNull(aliceDevice.sync().failure)
            assertEquals(3L, server.generation)
            assertNull(server.catchUpEpoch)

            assertNull(aliceDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(4L, carol.rosterOf(mlsGroupId = rejoined).epoch)
            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())
            assertEquals(listOf(CAROL to 3L), server.fetched.filter { it.first == CAROL })

            assertNull(aliceDevice.sync().failure)
            assertContentEquals(aliceDevice.group().groupKey, carolDevice.group().groupKey)
        }

    /** A Commit this device took, handed back as its acknowledgement was lost, is no replacement. */
    @Test
    fun `a Commit handed back after its acknowledgement was lost is not taken for a replacement`() = runBlocking<Unit> {
        bobDevice.renew()

        val update = server.messagesTo(CAROL).single()

        carolDevice.losesAcknowledgements = true
        carolDevice.sync()
        carolDevice.losesAcknowledgements = false

        assertEquals(listOf(update.uuid), server.messagesTo(CAROL).map { it.uuid })

        assertNull(carolDevice.sync().failure)
        assertNotNull(carolDevice.group().mlsGroupId)
        assertEquals(2L, carolDevice.group().keyGeneration)
        assertTrue(server.messagesTo(CAROL).isEmpty())
        assertTrue(server.requests.isEmpty())
    }

    /**
     * Carol pinned Mallory's key for Dave, whom Alice seats in two groups: both raise an alert. Carol
     * verifies his key through the first, which settles the second too, whose next pass takes the
     * Commit it refused, under the key she pinned.
     */
    @Test
    fun `a member's key confirmed in one group has the Commit another group refused for it taken`() =
        runBlocking<Unit> {
            val (other, aliceOther) = otherGroup()

            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())

            aliceSeatsDave()
            aliceSeatsDave(on = other, mlsGroupId = aliceOther)

            assertNull(carolDevice.sync().failure)
            assertEquals(setOf(GROUP, OTHER_GROUP), carolDevice.alerts.keys)

            assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
            assertNull(bobDevice.sync().failure)

            val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

            assertEquals(Result.Success(Unit), carolDevice.confirm(safetyNumber = found.safetyNumber))

            assertContentEquals(dave.signaturePublicKey(), carol.pinnedSignatureKey(userUuid = DAVE))
            assertTrue(carolDevice.alerts.isEmpty())

            carolDevice.sync()

            assertTrue(carolDevice.alerts.isEmpty())
            assertEquals(2L, carolDevice.group(OTHER_GROUP).keyGeneration)
            assertTrue(other.messagesTo(CAROL).isEmpty())

            val otherGroupId = assertNotNull(carolDevice.group(OTHER_GROUP).mlsGroupId)

            assertEquals(setOf(ALICE, CAROL, DAVE), carol.rosterOf(mlsGroupId = otherGroupId).memberUuids.toSet())
        }

    /**
     * Alice's confirmation of Bob's key stops once his key is pinned, the device locking: reopened,
     * the alert is one she settles with no digits left to compare, and finishing it has the group
     * rejoined as the confirmation would have.
     */
    @Test
    fun `a confirmation cut short after the key is pinned is finished without digits`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()
        carolDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        aliceDevice.locksAsFloorIsKept = true

        assertEquals(Result.Error(KeyAlertError.DeviceLocked), aliceDevice.confirm(safetyNumber = found.safetyNumber))

        assertContentEquals(bob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.alerts[GROUP])
        assertNotNull(aliceDevice.group().mlsGroupId)

        assertEquals(KeyToVerify.Trusted(memberUuid = BOB), aliceDevice.keyToVerify())
        assertEquals(Result.Success(Unit), aliceDevice.finish())

        assertTrue(aliceDevice.alerts.isEmpty())
        assertNull(aliceDevice.group().mlsGroupId)
        assertEquals(2L, aliceDevice.floors.read(userUuid = ALICE).getValue(GROUP).minEpoch)
        assertTrue(ALICE in server.requests)

        carolDevice.sync()
        assertNull(aliceDevice.sync().failure)
        assertEquals(3L, aliceDevice.group().keyGeneration)
    }

    /**
     * A key the group holds that this device pinned as the Commit was refused is not read from the
     * tree, which holds it, but from a GroupInfo of the epoch the Commit makes, which Carol publishes
     * once asked: holding it too, it is nothing to verify, and nothing to confirm or finish.
     */
    @Test
    fun `a key the device pinned as the Commit was refused is nothing to verify`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        val alert = assertNotNull(aliceDevice.alerts[GROUP])

        aliceDevice.alerts[GROUP] = GroupKeyAlertEntity(
            groupUuid = alert.groupUuid,
            memberUuid = alert.memberUuid,
            epoch = alert.epoch,
            messageUuid = alert.messageUuid,
            pinnedAtAlert = bob.signaturePublicKey(),
        )

        assertEquals(KeyToVerify.Waiting, aliceDevice.keyToVerify())
        assertTrue(ALICE in server.requests)

        assertNull(carolDevice.sync().failure)
        assertTrue(CAROL in server.groupInfos)

        assertEquals(KeyToVerify.NothingToVerify, aliceDevice.keyToVerify())

        val number = alice.safetyNumberForKey(peerUserUuid = BOB, peerSignatureKey = bob.signaturePublicKey())

        assertEquals(Result.Error(KeyAlertError.NothingToVerify), aliceDevice.confirm(safetyNumber = number))
        assertEquals(Result.Error(KeyAlertError.NothingToVerify), aliceDevice.finish())
        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.group().mlsGroupId)
    }

    /**
     * Alice's MLS store lost the group her database still names, while she pins for Bob the key she
     * did as his update was refused: no key can be read, and she verified none since. There is
     * nothing to verify, confirm or finish, and Bob is not readmitted, nor the group rejoined.
     */
    @Test
    fun `a group whose state is gone under the pin of the alert is nothing to verify`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        alice.deleteGroupOf(mlsGroupId = creation.mlsGroupId)

        assertEquals(KeyToVerify.NothingToVerify, aliceDevice.keyToVerify())
        assertEquals(Result.Error(KeyAlertError.NothingToVerify), aliceDevice.confirm(safetyNumber = found.safetyNumber))
        assertEquals(Result.Error(KeyAlertError.NothingToVerify), aliceDevice.finish())

        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.alerts[GROUP])
        assertTrue(aliceDevice.readmitted.isEmpty())
        assertNotNull(aliceDevice.group().mlsGroupId)
        assertTrue(ALICE !in server.requests)
    }

    /**
     * Alice's MLS store lost the group her database still names, the pin the one of the alert:
     * removing Bob, which is built in that state, cannot be done. She is told her phone failed,
     * not that the server could not be reached, and nothing changed.
     */
    @Test
    fun `a creator whose state of the group is gone is told the removal failed on the phone`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        alice.deleteGroupOf(mlsGroupId = creation.mlsGroupId)

        assertEquals(KeyToVerify.NothingToVerify, aliceDevice.keyToVerify())
        assertEquals(Result.Error(KeyAlertError.Storage), aliceDevice.reject())

        assertNotNull(aliceDevice.alerts[GROUP])
        assertTrue(server.replacements.isEmpty())
        assertEquals(listOf(ALICE, BOB, CAROL), server.members)
    }

    /**
     * Carol took Bob's update before version 6 recorded which message each key came from: Alice's
     * removal of Bob, which reverts it, is told from it by the links the server lists for the epoch
     * it makes, none of which opens under the key Carol holds of it, and Carol rejoins the group.
     */
    @Test
    fun `a replacement of a Commit taken before version 6 is told by the links and the member rejoins`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            carolDevice.keys[2L] = carolDevice.keys.getValue(2L).takenUnknowingly()

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertTrue(CAROL in server.requests)

            assertNull(aliceDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())
        }

    /**
     * Bob's update, which Carol's device took before version 6 recorded its message, handed back as
     * its acknowledgement was lost: the links the server lists for the epoch it makes open under the
     * key Carol holds of it, and it is no replacement.
     */
    @Test
    fun `a Commit taken before version 6 handed back again is told from a replacement by the links`() =
        runBlocking<Unit> {
            bobDevice.renew()

            val update = server.messagesTo(CAROL).single()

            carolDevice.losesAcknowledgements = true
            carolDevice.sync()
            carolDevice.losesAcknowledgements = false

            carolDevice.keys[2L] = carolDevice.keys.getValue(2L).takenUnknowingly()

            assertEquals(listOf(update.uuid), server.messagesTo(CAROL).map { it.uuid })

            assertNull(carolDevice.sync().failure)
            assertNotNull(carolDevice.group().mlsGroupId)
            assertEquals(2L, carolDevice.group().keyGeneration)
            assertTrue(server.messagesTo(CAROL).isEmpty())
            assertTrue(server.requests.isEmpty())
        }

    /**
     * Bob's update, which Carol's device took before version 6 recorded its message, is handed back
     * as its acknowledgement was lost, with Alice's removal of Carol after it: the server answers her
     * request for the links with a `404`, as it does a former member, which tells no replacement, and
     * her removal is read.
     */
    @Test
    fun `a Commit handed back to a member removed since is no replacement and the removal is read`() =
        runBlocking<Unit> {
            bobDevice.renew()

            carolDevice.losesAcknowledgements = true
            carolDevice.sync()
            carolDevice.losesAcknowledgements = false

            carolDevice.keys[2L] = carolDevice.keys.getValue(2L).takenUnknowingly()

            assertNull(aliceDevice.sync().failure)

            aliceRemoves(userUuid = CAROL)

            assertEquals(2, server.messagesTo(CAROL).size)
            assertEquals(Result.Error(NetworkError.NOT_FOUND), server.links(userUuid = CAROL))

            val pass = carolDevice.sync()

            assertNull(pass.failure)
            assertTrue(carolDevice.group().isLeft)
            assertEquals(listOf(GROUP), pass.removed.map { it.groupUuid })
        }

    /**
     * Carol took Bob's update before version 6 recorded its message, and Alice's removal of Bob
     * reverts it: the proxy in front of the server, redeployed, answers Carol's request for the
     * links with a `404`, though the server still lists the group to her. Her pass fails, the
     * replacement left unacknowledged and the group held, and the next one tells it by the links.
     */
    @Test
    fun `a replacement whose links the proxy answers 404 to a member still listed is told by the next pass`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            carolDevice.keys[2L] = carolDevice.keys.getValue(2L).takenUnknowingly()

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            val replacement = server.messagesTo(CAROL).single()
            val carolGroup = assertNotNull(carolDevice.group().mlsGroupId)

            carolDevice.linksAnswerNotFound = true

            assertEquals(GroupSyncError.Network(NetworkError.NOT_FOUND), carolDevice.sync().failure)
            assertEquals(listOf(replacement.uuid), server.messagesTo(CAROL).map { it.uuid })
            assertContentEquals(carolGroup, carolDevice.group().mlsGroupId)
            assertEquals(2L, carolDevice.group().keyGeneration)
            assertTrue(CAROL !in server.requests)

            carolDevice.linksAnswerNotFound = false

            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertTrue(CAROL in server.requests)
        }

    /**
     * Alice adds Dave to the group [on] holds, her MLS group [mlsGroupId], under the key of
     * [daveClient], apart from her device's sync, his device standing nowhere.
     */
    private suspend fun aliceSeatsDave(
        on: Server = server,
        mlsGroupId: ByteArray = creation.mlsGroupId,
        daveClient: MlsClient = dave,
    ): ByteArray {
        val added = alice.addMembersTo(
            mlsGroupId = mlsGroupId,
            invitees = listOf(daveClient.inviteeKeyPackage()),
            welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
        )

        alice.applyPendingCommitIn(mlsGroupId = mlsGroupId, groupUuid = on.groupUuid)

        on.seats(userUuid = DAVE, commit = added.commit, welcome = added.welcome)

        return added.welcome
    }

    /**
     * Alice removes Dave, whose device has him propose to leave and whose proposal every member's
     * group keeps, as only one processed without a policy does, and seats him again under the key of
     * [daveClient], in one Commit, apart from her device's sync. Dave joins from [welcome] first.
     */
    private suspend fun aliceSeatsDaveAgain(welcome: ByteArray, daveClient: MlsClient) {
        dave.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

        val daveGroup = dave.joinGroup(
            welcome = welcome,
            expectedGroupUuid = GROUP,
            expectedMembers = listOf(ALICE, BOB, CAROL),
            pinMembers = false,
        ).mlsGroupId

        val leaving = dave.loadGroup(mlsGroupId = daveGroup).use { it.proposeSelfRemove() }

        for ((client, mlsGroupId) in listOf(
            alice to creation.mlsGroupId,
            bob to checkNotNull(bobDevice.group().mlsGroupId),
            carol to checkNotNull(carolDevice.group().mlsGroupId),
        )) {
            client.loadGroup(mlsGroupId = mlsGroupId).use { group ->
                assertIs<ProcessedMessage.Proposal>(group.processIncomingMessage(message = leaving, policy = null))
            }
        }

        val added = alice.addMembersTo(
            mlsGroupId = creation.mlsGroupId,
            invitees = listOf(daveClient.inviteeKeyPackage()),
            welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
        )

        alice.applyPendingCommitIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

        server.stores(commit = added.commit, senderUuid = ALICE, departedMemberUuids = emptyList())
    }

    /** Alice removes [userUuid] from her group, apart from her device's sync. */
    private suspend fun aliceRemoves(userUuid: String) {
        val commit = alice.removeMembersFrom(mlsGroupId = creation.mlsGroupId, userUuids = listOf(userUuid))

        alice.applyPendingCommitIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

        server.stores(commit = commit, senderUuid = ALICE, departedMemberUuids = emptyList())
        server.members -= userUuid
    }

    /**
     * Another group of Alice's, [OTHER_GROUP], with Carol in it, each holding it as joined, Carol
     * pinning Alice as she did for the first: its server, and Alice's MLS group.
     */
    private fun otherGroup(): Pair<Server, ByteArray> {
        val created = alice.createGroup(
            groupUuid = OTHER_GROUP,
            invitees = listOf(carol.inviteeKeyPackage()),
            welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
        )

        val groupKey = alice.contentKeyIn(mlsGroupId = created.mlsGroupId, groupUuid = OTHER_GROUP)

        val other = Server(
            groupUuid = OTHER_GROUP,
            version = FIELDS.sealedAs(creator = alice, groupKey = groupKey, groupUuid = OTHER_GROUP),
            memberUuids = listOf(ALICE, CAROL),
        )

        servers[OTHER_GROUP] = other

        val carolGroup = carol.joinGroup(
            welcome = created.welcome,
            expectedGroupUuid = OTHER_GROUP,
            expectedMembers = listOf(ALICE),
            pinMembers = false,
        ).mlsGroupId

        aliceDevice.holds(held = other, mlsGroupId = created.mlsGroupId, groupKey = groupKey)
        carolDevice.holds(held = other, mlsGroupId = carolGroup, groupKey = groupKey)

        return other to created.mlsGroupId
    }

    /** Has [client] join Alice's group from its Welcome, pinning her, and returns their copy of it. */
    private fun joined(client: MlsClient): ByteArray {
        client.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

        return client.joinGroup(
            welcome = creation.welcome,
            expectedGroupUuid = GROUP,
            expectedMembers = listOf(ALICE, BOB, CAROL) - client.userUuid(),
            pinMembers = false,
        ).mlsGroupId
    }

    /**
     * The server as the API holds the group [groupUuid], Alice's, whose information is [version]: its
     * current members, first [memberUuids], those departed, its epoch, the messages it stores for each
     * member, every Commit for the epoch it is at alone, those the owner replaced undone, the requests
     * for a GroupInfo and the GroupInfos of the epoch it is in.
     */
    private inner class Server(val groupUuid: String, private val version: SealedGroupVersion, memberUuids: List<String>) {
        val members = memberUuids.toMutableList()
        val departed = mutableListOf<DepartedMemberDto>()
        var generation = FIRST_KEY_GENERATION

        /**
         * The generation the group had reached before the owner's replacement took it back further,
         * for the owner's device to climb back to, cleared once a Commit gets it there again.
         */
        var catchUpEpoch: Long? = null

        /** Every GroupInfo fetched, by whom and of which epoch. */
        val fetched = mutableListOf<Pair<String, Long>>()

        /** Who asks for a GroupInfo now, and every request taken, in order. */
        val requests = mutableSetOf<String>()
        val requested = mutableListOf<String>()

        /** The GroupInfos of the epoch the group is in, by who published them. */
        val groupInfos = linkedMapOf<String, ByteArray>()

        val replacements = mutableListOf<ReplaceGroupCommitBody>()
        val links = mutableListOf<GroupKeyLinkDto>()

        private val nonces = mutableSetOf<String>()
        private val queues = mutableMapOf<String, MutableList<GroupMessageDto>>()

        /** Every Commit stored, by the epoch it was built in, and the message holding it. */
        private val commits = mutableListOf<Pair<Long, String>>()
        private var messageCount = 0

        fun waitingFor(userUuid: String) = queues.getOrPut(userUuid) { mutableListOf() }

        fun messagesTo(userUuid: String): List<GroupMessageDto> = waitingFor(userUuid).toList()

        /** Stores [message], an application message from [senderUuid], for every current member but them. */
        fun posts(message: ByteArray, senderUuid: String) {
            val uuid = "${groupUuid.take(4)}-m${++messageCount}"

            (members - senderUuid).forEach { userUuid ->
                waitingFor(userUuid) += groupMessageOf(uuid = uuid, senderUuid = senderUuid, message = message)
            }
        }

        /** Stores [commit] from [senderUuid] for every current member but them, one epoch further. */
        fun stores(commit: ByteArray, senderUuid: String, departedMemberUuids: List<String>) {
            val uuid = "${groupUuid.take(4)}-m${++messageCount}"

            commits += generation to uuid
            generation += 1
            groupInfos.clear()

            if (catchUpEpoch?.let { generation >= it } == true) catchUpEpoch = null

            (members - senderUuid).forEach { userUuid ->
                waitingFor(userUuid) += groupMessageOf(
                    uuid = uuid,
                    senderUuid = senderUuid,
                    message = commit,
                    departedMemberUuids = departedMemberUuids,
                )
            }
        }

        /**
         * Alice's Commit adding [userUuid], stored for the members it finds, as an addition is, and the
         * Welcome letting them in, [welcome], stored for them.
         */
        fun seats(userUuid: String, commit: ByteArray, welcome: ByteArray) {
            stores(commit = commit, senderUuid = ALICE, departedMemberUuids = emptyList())
            members += userUuid
            waitingFor(userUuid) += groupMessageOf(uuid = "${groupUuid.take(4)}-m${++messageCount}", senderUuid = ALICE, message = welcome)
        }

        fun selfUpdate(senderUuid: String, body: SelfUpdateBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())

                GroupMembershipAnswer.Made
            }

        fun rejoin(senderUuid: String, body: RejoinGroupBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                waitingFor(senderUuid).clear()
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())
                requests -= senderUuid

                GroupMembershipAnswer.Made
            }

        fun removeDeparted(senderUuid: String, body: RemoveDepartedMembersBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(
                    commit = Base64.Default.decode(body.commitMessage),
                    senderUuid = senderUuid,
                    departedMemberUuids = body.removedMemberUuids,
                )
                departed.removeAll { it.userUuid in body.removedMemberUuids }

                GroupMembershipAnswer.Made
            }

        /**
         * The owner's replacement: every Commit from the epoch it names on undone, its message dropped
         * for whoever has yet to fetch it, and the links of the generations it led to, the group back
         * at that epoch, and the owner's stored in their place, for every current member, those it
         * removes included, the generation reached before it listed to climb back to.
         */
        fun replace(senderUuid: String, body: ReplaceGroupCommitBody): GroupMembershipAnswer {
            replacements += body

            val reached = generation
            val reverted = commits.filter { it.first >= body.replacesEpoch }.map { it.second }.toSet()

            queues.values.forEach { queue -> queue.removeAll { it.uuid in reverted } }
            commits.removeAll { it.second in reverted }
            links.removeAll { it.generation > body.replacesEpoch }
            generation = body.replacesEpoch
            groupInfos.clear()

            return taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())
                members -= body.removedMemberUuids.toSet()
                requests -= body.removedMemberUuids.toSet()

                if (reached > generation) catchUpEpoch = maxOf(catchUpEpoch ?: 0, reached)

                GroupMembershipAnswer.Made
            }
        }

        /** `DELETE /groups/{group_uuid}/membership`: [userUuid] departs. */
        fun leave(userUuid: String): GroupLeaveAnswer {
            members -= userUuid
            departed += DepartedMemberDto(userUuid = userUuid, leftAt = "2027-01-15T08:00:00.000Z")
            requests -= userUuid
            groupInfos -= userUuid

            return GroupLeaveAnswer.Left
        }

        private fun taken(
            senderUuid: String,
            nonce: String,
            commitMessage: String,
            previousKey: EncryptedFieldDto?,
            keyCopy: EncryptedFieldDto,
            take: () -> GroupMembershipAnswer,
        ): GroupMembershipAnswer {
            if (senderUuid !in members) return GroupMembershipAnswer.Failed(error = NetworkError.NOT_FOUND)

            if (nonce in nonces) return GroupMembershipAnswer.AlreadyMade

            if (commitEpochOf(Base64.Default.decode(commitMessage)) != generation) {
                return GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = generation)
            }

            val answer = take()

            if (answer != GroupMembershipAnswer.Made) return answer

            nonces += nonce
            previousKey?.let { links += GroupKeyLinkDto(generation = generation, publisherUuid = senderUuid, previousKey = it) }
            keyCopiesOf(senderUuid).copies[groupUuid] = keyCopy
            keyCopiesOf(senderUuid).generations[groupUuid] = generation

            return answer
        }

        fun requestRejoin(userUuid: String): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            requests += userUuid
            requested += userUuid

            return Result.Success(Unit)
        }

        fun groupInfos(userUuid: String): Result<List<GroupInfoPublisherDto>, NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            return Result.Success(groupInfos.keys.map { GroupInfoPublisherDto(publisherUuid = it, epoch = generation) })
        }

        fun groupInfoOf(userUuid: String, publisherUuid: String): Result<GroupInfoDto, NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            val groupInfo = groupInfos[publisherUuid] ?: return Result.Error(NetworkError.NOT_FOUND)

            fetched += userUuid to generation

            return Result.Success(
                GroupInfoDto(publisherUuid = publisherUuid, epoch = generation, groupInfo = Base64.Default.encode(groupInfo)),
            )
        }

        /** A GroupInfo of the group's epoch, kept while somebody else asks for one, as the API does. */
        fun publish(userUuid: String, groupInfo: ByteArray): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            if ((requests - userUuid).isEmpty()) return Result.Success(Unit)

            groupInfos -= userUuid
            groupInfos[userUuid] = groupInfo

            return Result.Success(Unit)
        }

        fun links(userUuid: String): Result<List<GroupKeyLinkDto>, NetworkError> =
            if (userUuid in members) Result.Success(links.sortedBy { it.generation }) else Result.Error(NetworkError.NOT_FOUND)

        fun publishLink(userUuid: String, generation: Long, previousKey: EncryptedFieldDto): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            if (links.none { it.generation == generation && it.publisherUuid == userUuid }) {
                links += GroupKeyLinkDto(generation = generation, publisherUuid = userUuid, previousKey = previousKey)
            }

            return Result.Success(Unit)
        }

        fun listing(userUuid: String): List<GroupDto> {
            if (userUuid !in members) return emptyList()

            val listed = listedGroupOf(
                uuid = groupUuid,
                ownerUuid = ALICE,
                version = version,
                memberUuids = members.toList(),
                keyGeneration = generation,
                departed = departed.toList(),
            ).copy(
                groupInfoWanted = (requests - userUuid).isNotEmpty() && userUuid !in groupInfos,
                catchUpEpoch = catchUpEpoch,
            )

            return listOf(keyCopiesOf(userUuid).listing(listed))
        }
    }

    /**
     * One member's device, holding Alice's group as joined, its MLS state in [mlsGroupId], unless
     * null, the device joining it through the group sync then, and any other a test has it hold, see
     * [holds], with the group sync, changer, sender, rejoiner, leaver
     * and key-change alerts every device runs, its pins changed in the library as
     * [MlsIdentityRepository.repin][mls.MlsIdentityRepository.repin] does.
     */
    private inner class Device(val client: MlsClient, val userUuid: String, mlsGroupId: ByteArray?) {
        val groups = mutableMapOf<String, GroupEntity>()
        val members = mutableMapOf<String, List<GroupMemberEntity>>()

        /** The keys this device holds of each group, by generation. */
        val keysByGroup = mutableMapOf<String, MutableMap<Long, GroupKeyEntity>>()

        /** The keys this device holds of Alice's group, by generation. */
        val keys: MutableMap<Long, GroupKeyEntity>
            get() = keysOf(GROUP)

        val signatureKeys = mutableMapOf<String, ByteArray>()

        val pending = mutableMapOf<String, PendingMembershipChangeEntity>()
        val outdated = mutableMapOf<String, PendingMembershipChangeEntity>()

        val resends = ResendsBooked()
        val keyCopies = keyCopiesOf(userUuid)
        private val groupKeyCopies = keyCopies.groupKeyCopies(groups)

        val alerts = mutableMapOf<String, GroupKeyAlertEntity>()
        val confirmations = mutableMapOf<String, RejoinConfirmationEntity>()
        val owedLeaves = mutableSetOf<String>()
        val floors = InMemoryRejoinFloorStore()

        /** Every member the vault's rejoin record of a group was to hold nothing against, see [GroupKeyAlerts.confirm]. */
        val readmitted = mutableListOf<Pair<String, String>>()

        /** Every pin changed, and every vault pin replaced, see [GroupKeyAlerts.confirm]. */
        val repinned = mutableListOf<Pair<String, ByteArray>>()
        val vaultRepins = mutableListOf<Triple<String, ByteArray, ByteArray>>()

        /** Whether the server takes no acknowledgement, which goes as a request whose answer is lost. */
        var losesAcknowledgements = false

        /**
         * Whether the proxy in front of the server answers the group sync's requests for the links
         * with a `404`, as it does while the server is redeployed.
         */
        var linksAnswerNotFound = false

        /** Whether the vault refuses the pin a key-change alert's settling replaces there. */
        var vaultRefuses = false

        /** Whether the device locks, once, as a key-change alert's settling keeps the rejoin floor. */
        var locksAsFloorIsKept = false

        /**
         * Whether the device stops, once, as a key-change alert's settling forgets the group whose
         * MLS state it deleted, or as the group sync forgets a branch the server replaced, as a
         * process that dies there would, the state gone and the database naming it still.
         */
        var stopsAsGroupIsForgotten = false
        var stopsAsBranchIsForgotten = false

        init {
            mlsGroupId?.let { holds(held = server, mlsGroupId = it, groupKey = firstKey) }
        }

        fun keysOf(groupUuid: String): MutableMap<Long, GroupKeyEntity> = keysByGroup.getOrPut(groupUuid) { mutableMapOf() }

        private fun serverOf(groupUuid: String) = servers.getValue(groupUuid)

        /** Has this device hold the group of [held] as joined, its MLS state in [mlsGroupId], at its first key, [groupKey]. */
        fun holds(held: Server, mlsGroupId: ByteArray, groupKey: ByteArray) {
            groups[held.groupUuid] = heldGroup(groupUuid = held.groupUuid, mlsGroupId = mlsGroupId, groupKey = groupKey)
            members[held.groupUuid] = held.members.map { memberOf(userUuid = it, groupUuid = held.groupUuid) }
            keysOf(held.groupUuid)[FIRST_KEY_GENERATION] =
                GroupKeyEntity(groupUuid = held.groupUuid, generation = FIRST_KEY_GENERATION, groupKey = groupKey)
            keyCopies.copies[held.groupUuid] =
                keyCopies.copyOf(groupKey = groupKey, sealedFor = held.groupUuid, keyGeneration = FIRST_KEY_GENERATION)
            keyCopies.generations[held.groupUuid] = FIRST_KEY_GENERATION
        }

        private val sender = GroupMembershipSender(
            addMembers = { _, _ -> error("Nobody adds anybody through a device here.") },
            removeMembers = { _, _ -> error("Nobody removes anybody by hand here.") },
            removeDeparted = { groupUuid, body -> serverOf(groupUuid).removeDeparted(senderUuid = userUuid, body = body) },
            replaceCommit = { groupUuid, body -> serverOf(groupUuid).replace(senderUuid = userUuid, body = body) },
            rejoin = { groupUuid, body -> serverOf(groupUuid).rejoin(senderUuid = userUuid, body = body) },
            selfUpdate = { groupUuid, body -> serverOf(groupUuid).selfUpdate(senderUuid = userUuid, body = body) },
            group = { groups[it] },
            listPending = { pending.values + outdated.values },
            dropPending = { pending.remove(it) },
            markOutdated = { groupUuid ->
                outdated[groupUuid] = checkNotNull(pending.remove(groupUuid)).copy(isOutdated = true)
            },
            dropOutdated = { outdated.remove(it) },
            forgetRejoin = { groupUuid ->
                groups[groupUuid] = groups.getValue(groupUuid).with(mlsGroupId = null)
                pending.remove(groupUuid)
                confirmations.remove(groupUuid)
            },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = ::record,
            rebuildWakeList = {},
            takeCommittedKey = { key, _ ->
                keysOf(key.groupUuid)[key.generation] = key
                groups[key.groupUuid] = groups.getValue(key.groupUuid).with(key = key)
                pending.remove(key.groupUuid)
            },
            client = { Result.Success(client) },
            receiveAccountDeletions = {},
            resendScheduler = resends,
        )

        private val changer: GroupMembershipChanger = GroupMembershipChanger(
            userUuid = { userUuid },
            restoreContacts = { Result.Success(Unit) },
            contacts = { listOf(ALICE, BOB, CAROL) - userUuid },
            blocked = { emptyList() },
            client = { Result.Success(client) },
            keyCopySealer = keyCopies::readSealer,
            consumeKeyPackage = { error("Nobody adds anybody through a device here.") },
            group = { groups[it] },
            hasPendingChange = { it in pending || it in outdated },
            hasKeyAlert = { it in alerts },
            savePending = { change -> pending[change.groupUuid] = change },
            outdatedChanges = { outdated.values.toList() },
            dropOutdated = { outdated.remove(it) },
            bookResend = sender::bookResend,
            send = sender::send,
            ownProfileKey = { null },
            contactProfileKey = { null },
            learnedProfileKey = { null },
            oweProfileKey = {},
            syncGroups = { groupSync.sync(contactsTakenIn = false) },
        )

        private val rejoinFloors = RejoinFloors(
            store = floors,
            userUuid = { userUuid },
            groups = { groups.values.toList() },
            memberUuidsOf = { groupUuid -> members[groupUuid].orEmpty().map { it.userUuid } },
            signedMemberUuidsOf = { signatureKeys.keys.toList() },
            pendingRejoins = { pending.values.filter { it.kind == MembershipChangeKind.REJOIN }.mapTo(HashSet()) { it.groupUuid } },
        )

        private val rejoiner = GroupRejoiner(
            client = { Result.Success(client) },
            keyCopySealer = keyCopies::readSealer,
            memberProfileBook = { Result.Success(MemberProfileBook.EMPTY) },
            rejoinFloorOf = rejoinFloors::of,
            groupsMissingSignatureKeys = { emptyList() },
            recordSignatureKeys = ::record,
            storedGroups = { groups.values.toList() },
            group = { groups[it] },
            hasPendingChange = { it in pending || it in outdated },
            isAwaitingConfirmation = { it in confirmations },
            listGroupInfos = { groupUuid -> serverOf(groupUuid).groupInfos(userUuid = userUuid) },
            groupInfoOf = { groupUuid, publisherUuid -> serverOf(groupUuid).groupInfoOf(userUuid = userUuid, publisherUuid = publisherUuid) },
            publishGroupInfo = { groupUuid, groupInfo -> serverOf(groupUuid).publish(userUuid = userUuid, groupInfo = groupInfo) },
            saveRejoin = { mlsGroupId, change, confirmation ->
                groups[change.groupUuid] = groups.getValue(change.groupUuid).with(mlsGroupId = mlsGroupId)
                pending[change.groupUuid] = change
                confirmations[change.groupUuid] = confirmation
            },
            bookResend = sender::bookResend,
            send = sender::send,
        )

        private val keyLinks = GroupKeyLinks(
            keysOwingLinks = {
                keysByGroup.values.flatMap { it.values }.filter { key ->
                    key.isLinkOwed && key.groupUuid !in confirmations &&
                        groups[key.groupUuid]?.let { !it.isLeft && it.mlsGroupId != null } == true
                }
            },
            heldKeys = { groupUuid -> keysOf(groupUuid).values.toList() },
            keyLinks = { groupUuid -> serverOf(groupUuid).links(userUuid = userUuid) },
            publishKeyLink = { groupUuid, generation, previousKey ->
                serverOf(groupUuid).publishLink(userUuid = userUuid, generation = generation, previousKey = previousKey)
            },
            markLinkSeen = { groupUuid, generation -> keysOf(groupUuid)[generation] = keysOf(groupUuid).getValue(generation).linkSeen() },
        )

        private val groupSync: GroupSync = GroupSync(
            userUuid = { userUuid },
            resendPending = { Result.Success(Unit) },
            resendMembershipChanges = sender::resendPending,
            openKeyCopies = { Result.Success(emptyMap()) },
            putUpKeyCopies = groupKeyCopies::putUp,
            restoreContacts = { Result.Success(Unit) },
            listGroups = { Result.Success(listing()) },
            storedGroups = { groups.values.toList() },
            declinedGroups = { emptyList() },
            listMessages = { groupUuid -> Result.Success(ListGroupMessagesResponse(messages = serverOf(groupUuid).messagesTo(userUuid))) },
            acknowledge = { groupUuid, messageUuids ->
                if (losesAcknowledgements) {
                    Result.Error(NetworkError.REQUEST_TIMEOUT)
                } else {
                    serverOf(groupUuid).waitingFor(userUuid).removeAll { it.uuid in messageUuids }
                    Result.Success(Unit)
                }
            },
            leave = { error("Nobody declines anything here.") },
            keyLinks = { groupUuid ->
                if (linksAnswerNotFound) Result.Error(NetworkError.NOT_FOUND) else serverOf(groupUuid).links(userUuid = userUuid)
            },
            isUnblockedContact = { true },
            client = { Result.Success(client) },
            save = { group, groupMembers, groupKeys, groupSignatureKeys ->
                groups[group.uuid] = group
                members[group.uuid] = groupMembers
                groupKeys.forEach { keysOf(group.uuid)[it.generation] = it }
                record(groupSignatureKeys)
            },
            memberUuidsOf = { groupUuid -> members[groupUuid].orEmpty().map { it.userUuid } },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = ::record,
            takeKeys = { groupUuid, taken ->
                taken.forEach { keysOf(groupUuid)[it.generation] = it }

                val newest = taken.maxBy { it.generation }
                val held = groups.getValue(groupUuid)

                if (newest.generation > held.keyGeneration) groups[groupUuid] = held.with(key = newest)
            },
            updateInformation = { _, _ -> error("Nobody edits anything here.") },
            markLeft = { groupUuid -> groups[groupUuid] = groups.getValue(groupUuid).with(isLeft = true) },
            recordDeclined = { error("Nobody declines anything here.") },
            forgetDeclined = { error("Nobody declines anything here.") },
            setAwaitingOwner = { groupUuid, isAwaitingOwner ->
                groups[groupUuid] = groups.getValue(groupUuid).with(isAwaitingOwner = isAwaitingOwner)
            },
            removeDeparted = changer::removeDepartedUnderGroupsLock,
            replaceRefused = changer::replaceUnderGroupsLock,
            remakeOutdated = changer::remakeOutdatedUnderGroupsLock,
            settleUnlisted = sender::settleUnlisted,
            keyOf = { _, _, _ -> error("Nobody edits anything here.") },
            checkKeyLinks = keyLinks::check,
            requestRejoin = { groupUuid -> serverOf(groupUuid).requestRejoin(userUuid = userUuid) },
            rejoinRestored = rejoiner::rejoinUnderGroupsLock,
            publishGroupInfos = rejoiner::publishUnderGroupsLock,
            recordMissingSignatureKeys = rejoiner::recordMissingSignatureKeys,
            fullName = { null },
            fullNameEvenIfHidden = { null },
            hasPendingChange = { it in pending },
            hasPendingCreation = { false },
            markDeleted = { error("Nobody deletes a group here.") },
            isBlocked = { false },
            setHandedProfileKey = { _, _ -> },
            rejoinConfirmation = { confirmations[it] },
            confirmRejoin = { confirmations -= it },
            takeOwnerKey = { _, _, _, _ -> },
            fillGap = { _, _ -> },
            restoreMemberProfiles = { Result.Success(Unit) },
            readMemberNames = { Result.Success(Unit) },
            backUpMemberProfiles = { Result.Success(Unit) },
            handOutProfileKey = { Result.Success(Unit) },
            renewLeaf = changer::renewLeafUnderGroupsLock,
            keyAlerts = { alerts.values.toList() },
            recordKeyAlert = { alert -> (alert.groupUuid !in alerts).also { if (it) alerts[alert.groupUuid] = alert } },
            deleteKeyAlert = { alerts.remove(it) },
            takenCommit = { groupUuid, generation -> keysOf(groupUuid)[generation] },
            keepRejoinFloor = { groupUuid, minEpoch -> rejoinFloors.keepFor(groupUuid = groupUuid, minEpoch = minEpoch) },
            rejoinFloorOf = rejoinFloors::of,
            forgetReplacedBranch = { groupUuid, epoch ->
                check(!stopsAsBranchIsForgotten.also { stopsAsBranchIsForgotten = false }) { "The device stopped." }

                keysOf(groupUuid).keys.removeAll { it > epoch }
                groups[groupUuid] = groups.getValue(groupUuid).with(key = keysOf(groupUuid).getValue(epoch), mlsGroupId = null)
            },
            rebuildWakeList = {},
            now = { 0L },
            resendScheduler = resends,
        )

        private val leaver = GroupLeaver(
            userUuid = { userUuid },
            group = { groups[it] },
            markLeftAndOweLeave = { groupUuid ->
                groups[groupUuid] = groups.getValue(groupUuid).with(isLeft = true)
                owedLeaves += groupUuid
            },
            rebuildWakeList = {},
            client = { Result.Success(client) },
            deleteKeyCopy = { Result.Success(Unit) },
            sendLeave = { groupUuid -> serverOf(groupUuid).leave(userUuid = userUuid) },
            forgetOwedLeave = {},
            resendScheduler = resends,
        )

        private val keyAlerts = GroupKeyAlerts(
            userUuid = { userUuid },
            alert = { alerts[it] },
            alertAsFlow = { flowOf(alerts[it]) },
            deleteAlert = { alerts.remove(it) },
            deleteOtherAlerts = { memberUuid, groupUuid ->
                alerts.values.removeAll { it.memberUuid == memberUuid && it.groupUuid != groupUuid }
            },
            group = { groups[it] },
            displayName = { flowOf(null) },
            verifiedSafetyNumber = { null },
            client = { Result.Success(client) },
            repin = { peerUuid, signatureKey ->
                val cleared = client.pinnedSignatureKey(userUuid = peerUuid)

                client.clearIdentityPin(userUuid = peerUuid)
                client.pinIdentity(userUuid = peerUuid, signatureKey = signatureKey)
                repinned += peerUuid to signatureKey

                Result.Success(cleared)
            },
            repinInVault = { peerUuid, cleared, pinned ->
                if (vaultRefuses) {
                    Result.Error(ContactSyncError.Vault(VaultError.Network(NetworkError.UNREACHABLE)))
                } else {
                    vaultRepins += Triple(peerUuid, cleared, pinned)
                    Result.Success(Unit)
                }
            },
            listGroups = { Result.Success(listing()) },
            listGroupInfos = { groupUuid -> serverOf(groupUuid).groupInfos(userUuid = userUuid) },
            groupInfoOf = { groupUuid, publisherUuid -> serverOf(groupUuid).groupInfoOf(userUuid = userUuid, publisherUuid = publisherUuid) },
            requestRejoin = { groupUuid -> serverOf(groupUuid).requestRejoin(userUuid = userUuid) },
            keepRejoinFloor = { groupUuid, minEpoch, readmitted ->
                check(!locksAsFloorIsKept.also { locksAsFloorIsKept = false }) { "The device is locked." }

                rejoinFloors.keepFor(groupUuid = groupUuid, minEpoch = minEpoch, readmitted = readmitted)
            },
            readmitInVault = { groupUuid, _, memberUuid ->
                readmitted += groupUuid to memberUuid
                Result.Success(Unit)
            },
            forgetForRejoin = { groupUuid ->
                check(!stopsAsGroupIsForgotten.also { stopsAsGroupIsForgotten = false }) { "The device stopped." }

                groups[groupUuid] = groups.getValue(groupUuid).with(mlsGroupId = null)
                pending.remove(groupUuid)
                alerts.remove(groupUuid)
            },
            leave = leaver::leave,
            removeMember = changer::replaceUnderGroupsLock,
            resendScheduler = resends,
        )

        suspend fun sync(): GroupSyncPass = groupSync.sync(contactsTakenIn = true)

        /** Every group this device holds, as the servers of those it is still a member of list them. */
        private fun listing(): List<GroupDto> = servers.values.flatMap { it.listing(userUuid = userUuid) }

        /** Renews the user's leaf in the group [groupUuid], as the sync does once it is due. */
        suspend fun renew(groupUuid: String = GROUP) {
            assertEquals(
                Result.Success(MembershipChangeOutcome.MADE),
                withGroupsLock { changer.renewLeafUnderGroupsLock(groupUuid = groupUuid) },
            )
        }

        suspend fun remove(userUuid: String) = changer.remove(groupUuid = GROUP, userUuids = setOf(userUuid))

        suspend fun keyToVerify(groupUuid: String = GROUP): KeyToVerify =
            assertIs<Result.Success<KeyToVerify>>(keyAlerts.keyToVerify(groupUuid = groupUuid)).data

        suspend fun confirm(safetyNumber: String, groupUuid: String = GROUP) =
            keyAlerts.confirm(groupUuid = groupUuid, safetyNumber = safetyNumber)

        suspend fun finish(groupUuid: String = GROUP) = keyAlerts.finish(groupUuid = groupUuid)

        suspend fun reject() = keyAlerts.reject(groupUuid = GROUP)

        /** Posts [text] into the group, as a member's device does. */
        suspend fun post(text: String) {
            val mlsGroupId = checkNotNull(group().mlsGroupId)

            server.posts(
                message = client.encryptApplicationMessage(mlsGroupId = mlsGroupId, payload = text.encodeToByteArray()),
                senderUuid = userUuid,
            )
        }

        fun group(groupUuid: String = GROUP) = groups.getValue(groupUuid)

        private fun record(recorded: List<GroupMemberSignatureKeyEntity>) {
            recorded.forEach { signatureKeys[it.userUuid] = it.signatureKey }
        }
    }
}

/** Has this client pin [signatureKey] for [userUuid] in place of whatever it pinned for them. */
private fun MlsClient.pinInstead(userUuid: String, signatureKey: ByteArray) {
    clearIdentityPin(userUuid = userUuid)
    pinIdentity(userUuid = userUuid, signatureKey = signatureKey)
}

private fun heldGroup(groupUuid: String, mlsGroupId: ByteArray, groupKey: ByteArray) = GroupEntity(
    uuid = groupUuid,
    title = FIELDS.title,
    description = FIELDS.description,
    currency = FIELDS.currency,
    infoRevision = FIRST_GROUP_REVISION,
    ownerUuid = ALICE,
    mlsGroupId = mlsGroupId,
    groupKey = groupKey,
    keyGeneration = FIRST_KEY_GENERATION,
    isBackedUp = true,
    isLeft = false,
    handedProfileKeyHash = null,
)

private fun memberOf(userUuid: String, groupUuid: String) =
    GroupMemberEntity(userUuid = userUuid, groupUuid = groupUuid, isAdmin = userUuid == ALICE)

private fun GroupEntity.with(
    key: GroupKeyEntity? = null,
    mlsGroupId: ByteArray? = this.mlsGroupId,
    isAwaitingOwner: Boolean = this.isAwaitingOwner,
    isLeft: Boolean = this.isLeft,
) = GroupEntity(
    uuid = uuid,
    title = title,
    description = description,
    currency = currency,
    infoRevision = infoRevision,
    ownerUuid = ownerUuid,
    mlsGroupId = mlsGroupId,
    groupKey = key?.groupKey ?: groupKey,
    keyGeneration = key?.generation ?: keyGeneration,
    isBackedUp = isBackedUp,
    isLeft = isLeft,
    handedProfileKeyHash = handedProfileKeyHash,
    isAwaitingOwner = isAwaitingOwner,
)

/** [this] as a version 5 database leaves it once migrated: taken from no known Commit, see [GroupKeyEntity.commitMessageUuid]. */
private fun GroupKeyEntity.takenUnknowingly() = GroupKeyEntity(
    groupUuid = groupUuid,
    generation = generation,
    groupKey = groupKey,
    isLinkOwed = isLinkOwed,
    isRecovered = isRecovered,
)

private fun GroupKeyEntity.linkSeen() = GroupKeyEntity(
    groupUuid = groupUuid,
    generation = generation,
    groupKey = groupKey,
    isRecovered = isRecovered,
    commitMessageUuid = commitMessageUuid,
    isOwnCommit = isOwnCommit,
)
