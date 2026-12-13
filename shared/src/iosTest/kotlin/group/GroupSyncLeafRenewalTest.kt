package group

import contact.ProfileKeyUpdate
import database.data.local.entity.GroupEntity
import database.data.local.entity.GroupKeyEntity
import database.data.local.entity.GroupMemberEntity
import database.data.local.entity.MembershipChangeKind
import database.data.local.entity.PendingMembershipChangeEntity
import database.data.local.entity.RejoinConfirmationEntity
import database.domain.CurrencyCatalog
import kotlinx.coroutines.runBlocking
import message.ResendsBooked
import mls.InMemoryMlsStore
import mls.applyPendingCommitIn
import mls.commitEpochOf
import mls.discardPendingCommitIn
import mls.encryptApplicationMessage
import mls.inviteeKeyPackage
import mls.rosterOf
import mls.updateIn
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsNamespace
import uniffi.lidory_crypto_core.generateSymmetricEncryptionKey
import util.NetworkError
import util.Result
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val DAVE = "44444444-4444-4444-4444-444444444444"
private const val ERIN = "55555555-5555-5555-5555-555555555555"
private const val MALLORY = "77777777-7777-7777-7777-777777777777"

private const val GROUP = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

/** A second group of Alice's, with Bob alone, for a test that has him in two. */
private const val TRIP = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

/** When Carol left the group, for a test that has her depart, as the server lists it. */
private const val CAROL_LEFT_AT = "2027-01-15T08:00:00.000Z"

/** What the group is created with. */
private val FIELDS = GroupFields(
    title = "Ski trip",
    description = "Chalet and lift passes",
    currency = CurrencyCatalog.defaultCurrency,
)

/**
 * What the group syncs of the members of Alice's group make of the renewal of their own leaf, see
 * [GroupSync.renewLeaves]: an update due a week after a member's last Commit the server took, give
 * or take, and at once once they joined from their last-resort key package, sent through the
 * server's route for it, see [GroupApi.selfUpdate], and taken by every other member's device; and
 * what the sender makes of what the server answers it, see [GroupMembershipSender].
 *
 * Alice created the group with Bob and Carol, who hold it from the start, Dave, whose Welcome was
 * sealed to a one-time key package of his, and Erin, whose Welcome was sealed to her last-resort
 * key package, whose devices join it through the sync where a test has them do so. Every
 * change is built and sent by [GroupMembershipChanger] and [GroupMembershipSender] themselves, with
 * every MLS client made through the library, the database stood in for on each device, and the
 * server by [Server], which holds to one Commit per epoch as the API does.
 */
class GroupSyncLeafRenewalTest {

    private val aliceStore = InMemoryMlsStore()
    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = aliceStore)
    private val bob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 2 }, store = InMemoryMlsStore())
    private val carol = MlsClient(userUuid = CAROL, secret = ByteArray(32) { 3 }, store = InMemoryMlsStore())
    private val dave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 4 }, store = InMemoryMlsStore())
    private val erin = MlsClient(userUuid = ERIN, secret = ByteArray(32) { 5 }, store = InMemoryMlsStore())
    private val mallory = MlsClient(userUuid = MALLORY, secret = ByteArray(32) { 7 }, store = InMemoryMlsStore())

    private val creation = alice.createGroup(
        groupUuid = GROUP,
        invitees = listOf(
            bob.inviteeKeyPackage(),
            carol.inviteeKeyPackage(),
            dave.inviteeKeyPackage(),
            erin.inviteeKeyPackage(isLastResort = true),
        ),
        welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
    )

    /** The key of the epoch the creation leaves the group at, which its information is sealed under. */
    private val firstKey = alice.contentKeyIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

    private val bobGroupId = joined(bob)
    private val carolGroupId = joined(carol)

    private val server = Server()

    /** The time on every device, in milliseconds since the epoch, unless a test moves it. */
    private var now = 1_800_000_000_000L

    private val aliceDevice = Device(client = alice, userUuid = ALICE, mlsGroupId = creation.mlsGroupId)
    private val bobDevice = Device(client = bob, userUuid = BOB, mlsGroupId = bobGroupId, leafRenewalDueAt = now)
    private val carolDevice = Device(client = carol, userUuid = CAROL, mlsGroupId = carolGroupId)

    /** Bob's leaf due: his device sends the update, and Alice's and Carol's take it from him. */
    @Test
    fun `a member's update due is sent and taken by every other member`() = runBlocking<Unit> {
        val pass = bobDevice.sync()

        assertNull(pass.failure)

        val update = server.updates.single()

        assertEquals(FIRST_KEY_GENERATION, commitEpochOf(Base64.Default.decode(update.commitMessage)))
        assertEquals(2L, server.generation)
        assertEquals(2L, bobDevice.group().keyGeneration)
        assertTrue(bobDevice.group().isBackedUp)
        assertTrue(bobDevice.pending.isEmpty())
        assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
        assertRenewedAt(bobDevice.group(), renewedAt = now)

        assertNull(aliceDevice.sync().failure)
        assertNull(carolDevice.sync().failure)

        for (device in listOf(aliceDevice, carolDevice)) {
            assertEquals(2L, device.group().keyGeneration)
            assertContentEquals(bobDevice.group().groupKey, device.group().groupKey)
            assertFalse(device.group().isAwaitingOwner)
            assertEquals(rowsOf(ALICE, BOB, CAROL, DAVE, ERIN), device.memberRows())
            assertTrue(server.messageUuidOf(Base64.Default.decode(update.commitMessage)) in device.acknowledged)
        }

        assertEquals(setOf(ALICE, BOB, CAROL, DAVE, ERIN), alice.rosterOf(mlsGroupId = creation.mlsGroupId).memberUuids.toSet())
        assertEquals(1, server.updates.size)
    }

    /** The creator renews hers through the same route, which every member's device takes alike. */
    @Test
    fun `the creator's update due is taken by every member`() = runBlocking<Unit> {
        aliceDevice.dueAt(now)

        assertNull(aliceDevice.sync().failure)
        assertNull(carolDevice.sync().failure)

        assertEquals(1, server.updates.size)
        assertTrue(server.replacements.isEmpty())
        assertEquals(2L, carolDevice.group().keyGeneration)
        assertContentEquals(aliceDevice.group().groupKey, carolDevice.group().groupKey)
    }

    /** Nothing is sent before it is due, and the sync that would renew it is booked, rounded up to the second. */
    @Test
    fun `an update not due yet is not sent and its renewal is booked`() = runBlocking<Unit> {
        bobDevice.dueAt(now + 2.days.inWholeMilliseconds + 500)

        assertNull(bobDevice.sync().failure)

        assertTrue(server.updates.isEmpty())
        assertEquals(listOf(2.days.inWholeSeconds + 1), bobDevice.resends.seconds)

        now += 2.days.inWholeMilliseconds + 500

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
    }

    /**
     * Joined from Erin's last-resort key package, which outlives the join: the very pass that joins
     * the group renews her leaf there, and every other member's device takes it.
     */
    @Test
    fun `a join from the last-resort key package sends an update in the same pass`() = runBlocking<Unit> {
        val erinDevice = Device(client = erin, userUuid = ERIN, mlsGroupId = null)

        bobDevice.dueAt(now + 1.days.inWholeMilliseconds)
        erin.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())
        erinDevice.receive(groupMessageOf(uuid = "welcome", senderUuid = ALICE, message = creation.welcome))

        val pass = erinDevice.sync()

        assertNull(pass.failure)
        assertEquals(GROUP, pass.joined.single().groupUuid)
        assertEquals(1, server.updates.size)
        assertEquals(2L, erinDevice.group().keyGeneration)
        assertTrue(erinDevice.pending.isEmpty())
        assertRenewedAt(erinDevice.group(), renewedAt = now)

        assertNull(bobDevice.sync().failure)

        assertContentEquals(erinDevice.group().groupKey, bobDevice.group().groupKey)
    }

    /** From a one-time key package, which the join spends: due a period on, as after a Commit of his. */
    @Test
    fun `a join from a one-time key package renews nothing until a period on`() = runBlocking<Unit> {
        val daveDevice = Device(client = dave, userUuid = DAVE, mlsGroupId = null)

        dave.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())
        daveDevice.receive(groupMessageOf(uuid = "welcome", senderUuid = ALICE, message = creation.welcome))

        val pass = daveDevice.sync()

        assertNull(pass.failure)
        assertEquals(GROUP, pass.joined.single().groupUuid)
        assertTrue(server.updates.isEmpty())
        assertRenewedAt(daveDevice.group(), renewedAt = now)
    }

    /**
     * Alice's leaf due, and Carol departed: the removal Alice's device makes is a Commit of hers,
     * which renews her leaf, so no update goes, and the clock starts over from it.
     */
    @Test
    fun `a Commit of the user's own taken resets the clock and sends no update`() = runBlocking<Unit> {
        aliceDevice.dueAt(now)
        server.departs(CAROL)

        assertNull(aliceDevice.sync().failure)

        assertEquals(listOf(CAROL), server.departedRemovals.single().removedMemberUuids)
        assertTrue(server.updates.isEmpty())
        assertRenewedAt(aliceDevice.group(), renewedAt = now)
    }

    /** Any Commit of theirs, a removal by hand too, whenever it was due. */
    @Test
    fun `a removal the user asked for resets the clock of a renewal not due yet`() = runBlocking<Unit> {
        aliceDevice.dueAt(now + 1.days.inWholeMilliseconds)

        assertEquals(Result.Success(MembershipChangeOutcome.MADE), aliceDevice.remove(CAROL))

        assertRenewedAt(aliceDevice.group(), renewedAt = now)
    }

    /**
     * Carol's update took the epoch Bob's was built in: refused for it, Bob's is discarded, his
     * device reads Carol's, and makes his anew over it, which the server takes.
     */
    @Test
    fun `an update beaten to its epoch is made again once the group is read`() = runBlocking<Unit> {
        server.onUpdate = {
            server.onUpdate = {}
            carolUpdates()
        }

        assertNull(bobDevice.sync().failure)

        assertEquals(2, server.updates.size)
        assertEquals(3L, server.generation)
        assertEquals(3L, bobDevice.group().keyGeneration)
        assertTrue(bobDevice.pending.isEmpty())
        assertRenewedAt(bobDevice.group(), renewedAt = now)

        assertNull(aliceDevice.sync().failure)

        assertContentEquals(bobDevice.group().groupKey, aliceDevice.group().groupKey)
    }

    /** Beaten once more as it is made anew: once at most in a pass, the next one makes it. */
    @Test
    fun `an update beaten to its epoch twice is left due for the next pass`() = runBlocking<Unit> {
        server.onUpdate = {
            server.onUpdate = {
                server.onUpdate = {}
                carolUpdates()
            }
            carolUpdates()
        }

        assertEquals(GroupSyncError.Membership(GroupMembershipError.Outdated), bobDevice.sync().failure)

        assertEquals(2, server.updates.size)
        assertTrue(bobDevice.pending.isEmpty())
        assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
        assertEquals(2L, bobDevice.group().keyGeneration)
        assertEquals(now, bobDevice.group().leafRenewalDueAt)

        assertNull(bobDevice.sync().failure)

        assertEquals(3, server.updates.size)
        assertEquals(4L, bobDevice.group().keyGeneration)
        assertEquals(server.generation, bobDevice.group().keyGeneration)
    }

    /**
     * A server that takes no update yet answers `404`: the update goes, nothing waits on it, the
     * pass fails nothing, and the next is due a day on, which the sync is booked for, besides the
     * resend booked before any change first goes out.
     */
    @Test
    fun `an update answered 404 is discarded and tried again a day on`() = runBlocking<Unit> {
        server.isUpdateReleased = false

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
        assertTrue(bobDevice.pending.isEmpty())
        assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
        assertEquals(FIRST_KEY_GENERATION, bobDevice.group().keyGeneration)
        assertEquals(now + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
        assertEquals(listOf(60L, LEAF_RENEWAL_BACKOFF.inWholeSeconds), bobDevice.resends.seconds)

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)

        server.isUpdateReleased = true
        now += LEAF_RENEWAL_BACKOFF.inWholeMilliseconds

        assertNull(bobDevice.sync().failure)

        assertEquals(2, server.updates.size)
        assertEquals(2L, bobDevice.group().keyGeneration)
    }

    /**
     * Not heard to be taken, then answered `404` as it is sent again once that send can no longer be
     * stored: the listing shows the group still in the epoch it was built in, so no send of it was
     * stored, and it goes, the group read in the same pass, what Carol posted meanwhile among it,
     * and the update due a day on.
     */
    @Test
    fun `an update answered 404 as it is sent again is discarded once the listing shows it unstored`() =
        runBlocking<Unit> {
            server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

            assertNull(bobDevice.sync().failure)

            assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
            assertEquals(listOf(60L, 60L), bobDevice.resends.seconds)

            now += COMMIT_REQUEST_LIFETIME.inWholeMilliseconds
            server.isUpdateReleased = false
            bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost()))

            val pass = bobDevice.sync()

            assertNull(pass.failure)
            assertTrue(bobDevice.pending.isEmpty())
            assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
            assertEquals(2, server.updates.size)
            assertEquals(FIRST_KEY_GENERATION, bobDevice.group().keyGeneration)
            assertEquals(listOf("post"), bobDevice.acknowledged)
            assertEquals(now + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
            assertEquals(listOf(60L, 60L, LEAF_RENEWAL_BACKOFF.inWholeSeconds), bobDevice.resends.seconds)
        }

    /**
     * Its answer lost, the update was stored all the same, and the server answers `404` as it is
     * sent again: the listing shows the group past the epoch it was built in, which says nothing of
     * whose Commit took it, so the update waits, booking nothing, until the server answers it.
     */
    @Test
    fun `an update answered 404 as it is sent again is kept while the listing is past its epoch`() =
        runBlocking<Unit> {
            server.losesAnswer = true

            assertNull(bobDevice.sync().failure)

            assertEquals(2L, server.generation)

            now += COMMIT_REQUEST_LIFETIME.inWholeMilliseconds
            server.isUpdateReleased = false

            assertNull(bobDevice.sync().failure)

            assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
            assertEquals(listOf(60L, 60L), bobDevice.resends.seconds)

            server.isUpdateReleased = true

            assertNull(bobDevice.sync().failure)

            assertTrue(bobDevice.pending.isEmpty())
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertEquals(1, server.updates.map { it.nonce }.toSet().size)
            assertRenewedAt(bobDevice.group(), renewedAt = now)
        }

    /**
     * Over the server's limit: nothing was stored, so the update goes rather than hold the group
     * back, and is due once the limit lets one through, which the sync is booked for.
     */
    @Test
    fun `an update over the limit waits for the limit to lift`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 30)

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
        assertEquals(now + 30.seconds.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
        assertTrue(30L in bobDevice.resends.seconds)

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)

        now += 30.seconds.inWholeMilliseconds

        assertNull(bobDevice.sync().failure)

        assertEquals(2, server.updates.size)
        assertEquals(2L, bobDevice.group().keyGeneration)
    }

    /** Dropped, the update holds nothing back: what Alice commits meanwhile is read at once. */
    @Test
    fun `an update over the limit leaves the group read`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 3_600)

        bobDevice.sync()
        aliceUpdates()

        assertNull(bobDevice.sync().failure)

        assertEquals(2L, bobDevice.group().keyGeneration)
        assertEquals(1, server.updates.count { server.isFrom(it, BOB) })
    }

    /**
     * Not heard to be taken: the group waits for it, read once the server is heard, and so does
     * nothing else of the user's. Sent again by the next sync, which applies it then.
     */
    @Test
    fun `an update not heard to be taken is sent again and applied`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertNull(bobDevice.sync().failure)

        assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
        assertTrue(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertEquals(2L, bobDevice.group().keyGeneration)
        assertEquals(1, server.updates.map { it.nonce }.toSet().size)
        assertRenewedAt(bobDevice.group(), renewedAt = now)
    }

    /**
     * Carol's application message, in the epoch before Bob's update: read before the update is
     * made, and acknowledged, the update holding back none of it.
     */
    @Test
    fun `what the members posted is read before the update`() = runBlocking<Unit> {
        val carolKey = generateSymmetricEncryptionKey()

        bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost(profileKey = carolKey)))

        assertNull(bobDevice.sync().failure)

        assertContentEquals(carolKey, bobDevice.ownerKeys[CAROL])
        assertEquals(listOf("post"), bobDevice.acknowledged)
        assertEquals(1, server.updates.size)
    }

    /**
     * Alice's removal of Carol not heard to be taken, and her leaf due: no update is built over a
     * change waiting on the server, nor once it is taken, which renewed her leaf.
     */
    @Test
    fun `no update is built over a change of the user's waiting on the server`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertEquals(Result.Success(MembershipChangeOutcome.PENDING), aliceDevice.remove(CAROL))

        aliceDevice.dueAt(now)
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertEquals(GroupSyncError.Network(NetworkError.REQUEST_TIMEOUT), aliceDevice.sync().failure)

        assertTrue(server.updates.isEmpty())
        assertEquals(MembershipChangeKind.REMOVAL, aliceDevice.pending[GROUP]?.kind)

        assertNull(aliceDevice.sync().failure)

        assertTrue(server.updates.isEmpty())
        assertTrue(aliceDevice.pending.isEmpty())
        assertRenewedAt(aliceDevice.group(), renewedAt = now)
    }

    /**
     * Bob's device behind the server, Carol's Commit adding Mallory every device refuses: the server takes
     * no Commit of the epoch it is at, so nothing is sent until the owner's replacement takes it back
     * in step.
     */
    @Test
    fun `a group waiting for its owner is not renewed until in step`() = runBlocking<Unit> {
        server.stores(commit = carolsForgedAddition(), senderUuid = CAROL, departedMemberUuids = emptyList())

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.group().isAwaitingOwner)
        assertTrue(server.updates.isEmpty())
        assertTrue(bobDevice.resends.seconds.isEmpty())

        assertNull(aliceDevice.sync().failure)
        assertNull(bobDevice.sync().failure)

        assertFalse(bobDevice.group().isAwaitingOwner)
        assertEquals(1, server.updates.count { server.isFrom(it, BOB) })
    }

    /** Rejoined after a log-out and confirmed by no member yet: the update would link its keys back. */
    @Test
    fun `a rejoined group no member confirmed yet is not renewed`() = runBlocking<Unit> {
        bobDevice.confirmations += GROUP

        assertNull(bobDevice.sync().failure)

        assertTrue(server.updates.isEmpty())

        bobDevice.confirmations -= GROUP

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
    }

    /**
     * Held before this device kept track of renewals: given a first one within a period, so that the
     * first sync of the build renews no group at once.
     */
    @Test
    fun `a group held before renewals were tracked is given one within a period`() = runBlocking<Unit> {
        bobDevice.dueAt(null)

        assertNull(bobDevice.sync().failure)

        assertTrue(server.updates.isEmpty())

        val dueAt = assertNotNull(bobDevice.group().leafRenewalDueAt)

        assertTrue(dueAt in now..now + LEAF_RENEWAL_PERIOD.inWholeMilliseconds)
    }

    /**
     * Bob in two groups, the update route not released: the first update answered `404` has every
     * renewal due within the day wait a day on, the other group's included, so that one sync a day
     * asks, whatever the number of groups, and none in between.
     */
    @Test
    fun `a 404 to an update as it first goes out has every group wait a day`() = runBlocking<Unit> {
        val trip = alice.createGroup(
            groupUuid = TRIP,
            invitees = listOf(bob.inviteeKeyPackage()),
            welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
        )
        val tripKey = alice.contentKeyIn(mlsGroupId = trip.mlsGroupId, groupUuid = TRIP)
        val bobTripId = bob.joinGroup(
            welcome = trip.welcome,
            expectedGroupUuid = TRIP,
            expectedMembers = listOf(ALICE),
            pinMembers = false,
        ).mlsGroupId
        val tripDueAt = now + 2.hours.inWholeMilliseconds

        server.otherGroups += listedGroupOf(
            uuid = TRIP,
            ownerUuid = ALICE,
            version = FIELDS.sealedAs(creator = alice, groupKey = tripKey, groupUuid = TRIP),
            memberUuids = listOf(ALICE, BOB),
        )
        bobDevice.holds(groupUuid = TRIP, mlsGroupId = bobTripId, groupKey = tripKey, leafRenewalDueAt = tripDueAt)
        server.isUpdateReleased = false

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
        assertEquals(now + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
        assertEquals(now + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds, bobDevice.group(TRIP).leafRenewalDueAt)
        assertEquals(listOf(60L, LEAF_RENEWAL_BACKOFF.inWholeSeconds), bobDevice.resends.seconds)

        now = tripDueAt

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
    }

    /**
     * Its first send held up on its way in, Bob's update is sent again and heard `429`, a day's
     * `Retry-After`: the first send may still be stored, so the update is kept, and sent again once
     * that send can no longer be, not a day on. Stored meanwhile, the server answers it `409`, and
     * Bob's device applies it, in step with the members who took it.
     */
    @Test
    fun `an update heard 429 as it is sent again is kept while its lost send may still be stored`() =
        runBlocking<Unit> {
            val firstSentAt = now

            server.holdsBackNextUpdate = true

            assertNull(bobDevice.sync().failure)

            assertEquals(firstSentAt, bobDevice.pending[GROUP]?.sentAt)

            now += 60.seconds.inWholeMilliseconds
            server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 1.days.inWholeSeconds)

            assertNull(bobDevice.sync().failure)

            assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
            assertEquals(firstSentAt, bobDevice.pending[GROUP]?.sentAt)
            assertTrue(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
            assertEquals(COMMIT_REQUEST_LIFETIME.inWholeSeconds - 60, bobDevice.resends.seconds.last())

            server.storeHeldBack()
            now = firstSentAt + COMMIT_REQUEST_LIFETIME.inWholeMilliseconds

            assertNull(bobDevice.sync().failure)

            assertTrue(bobDevice.pending.isEmpty())
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertFalse(bobDevice.group().isAwaitingOwner)
            assertEquals(1, server.updates.map { it.nonce }.toSet().size)

            assertNull(carolDevice.sync().failure)

            assertContentEquals(bobDevice.group().groupKey, carolDevice.group().groupKey)
        }

    /** As for a `429`: a `404` to a resend says nothing of the send before it, still under way. */
    @Test
    fun `an update heard 404 as it is sent again is kept while its lost send may still be stored`() =
        runBlocking<Unit> {
            server.holdsBackNextUpdate = true

            assertNull(bobDevice.sync().failure)

            now += 60.seconds.inWholeMilliseconds
            server.isUpdateReleased = false

            assertNull(bobDevice.sync().failure)

            assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
            assertEquals(FIRST_KEY_GENERATION, server.generation)

            server.storeHeldBack()
            server.isUpdateReleased = true
            now += COMMIT_REQUEST_LIFETIME.inWholeMilliseconds

            assertNull(bobDevice.sync().failure)

            assertTrue(bobDevice.pending.isEmpty())
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertFalse(bobDevice.group().isAwaitingOwner)
        }

    /**
     * Once the send whose answer was lost can no longer be stored, a `429` to the next drops the
     * update as for a first send, and the group is read in the same pass, what Carol posted
     * meanwhile among it, the update due once the limit lifts.
     */
    @Test
    fun `an update heard 429 as it is sent again once its lost send lapsed goes and the group is read`() =
        runBlocking<Unit> {
            server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

            assertNull(bobDevice.sync().failure)

            now += COMMIT_REQUEST_LIFETIME.inWholeMilliseconds
            server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 1.days.inWholeSeconds)
            bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost()))

            assertNull(bobDevice.sync().failure)

            assertTrue(bobDevice.pending.isEmpty())
            assertFalse(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
            assertEquals(listOf("post"), bobDevice.acknowledged)
            assertEquals(now + 1.days.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
        }

    /**
     * Its first send's answer lost, Bob's update is sent again once he set his clock back a day, and
     * heard `429`: a send dated later than the clock counts as one that can no longer be stored, so
     * the update goes as for a first send, and the group is read, rather than held a day.
     */
    @Test
    fun `an update whose lost send is dated later than the clock goes as one lapsed`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertNull(bobDevice.sync().failure)

        now -= 1.days.inWholeMilliseconds
        server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 30)
        bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost()))

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertEquals(listOf("post"), bobDevice.acknowledged)
        assertEquals(now + 30.seconds.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
    }

    /**
     * Bob's clock set back a day as his update is sent again, which hears `429` while the send
     * before it may still be stored: the update is kept, and the next sync booked no further off
     * than such a send can last, not a day and more.
     */
    @Test
    fun `an update kept for its lost send waits no longer than a request lasts`() = runBlocking<Unit> {
        server.holdsBackNextUpdate = true

        assertNull(bobDevice.sync().failure)

        now += 60.seconds.inWholeMilliseconds
        server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 1.days.inWholeSeconds)
        server.onUpdate = { now -= 1.days.inWholeMilliseconds }

        assertNull(bobDevice.sync().failure)

        assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
        assertTrue(COMMIT_REQUEST_LIFETIME.inWholeSeconds in bobDevice.resends.seconds)
    }

    /**
     * Its first send held up on its way in, Bob's update is sent again and heard the JSON `409`
     * naming the epoch it was built in, which holds back a device yet to acknowledge a Commit sent
     * to it: the first send may still be stored once it did, so the update is kept, the group left
     * unread, and sent again once that send can no longer be. Stored meanwhile, the server answers
     * it `409`, and Bob's device applies it, in step with the members who took it.
     */
    @Test
    fun `an update held back as it is sent again is kept while its lost send may still be stored`() =
        runBlocking<Unit> {
            val firstSentAt = now

            server.holdsBackNextUpdate = true

            assertNull(bobDevice.sync().failure)

            now += 60.seconds.inWholeMilliseconds
            server.answers += GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = FIRST_KEY_GENERATION)
            bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost()))

            assertNull(bobDevice.sync().failure)

            assertEquals(MembershipChangeKind.SELF_UPDATE, bobDevice.pending[GROUP]?.kind)
            assertEquals(firstSentAt, bobDevice.pending[GROUP]?.sentAt)
            assertTrue(bob.rosterOf(mlsGroupId = bobGroupId).hasPendingCommit)
            assertTrue(bobDevice.acknowledged.isEmpty())
            assertEquals(COMMIT_REQUEST_LIFETIME.inWholeSeconds - 60, bobDevice.resends.seconds.last())

            server.storeHeldBack()
            now = firstSentAt + COMMIT_REQUEST_LIFETIME.inWholeMilliseconds

            assertNull(bobDevice.sync().failure)

            assertTrue(bobDevice.pending.isEmpty())
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertFalse(bobDevice.group().isAwaitingOwner)
            assertEquals(1, server.updates.map { it.nonce }.toSet().size)

            assertNull(carolDevice.sync().failure)

            assertContentEquals(bobDevice.group().groupKey, carolDevice.group().groupKey)
        }

    /**
     * Once the send whose answer was lost can no longer be stored, the same `409` is a refusal for
     * its epoch as any: the update goes, the group is read, what Carol posted meanwhile among it,
     * and the update is made anew in the same pass.
     */
    @Test
    fun `an update held back as it is sent again once its lost send lapsed is made anew`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertNull(bobDevice.sync().failure)

        now += COMMIT_REQUEST_LIFETIME.inWholeMilliseconds
        server.answers += GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = FIRST_KEY_GENERATION)
        bobDevice.receive(groupMessageOf(uuid = "post", senderUuid = CAROL, message = carolPost()))

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertEquals(listOf("post"), bobDevice.acknowledged)
        assertEquals(3, server.updates.size)
        assertEquals(2L, server.generation)
        assertEquals(2L, bobDevice.group().keyGeneration)
    }

    /**
     * Not heard to be taken, and sent again once Carol's update took its epoch: the `409` names the
     * epoch hers took the group to, not the one Bob's was built in, so no send of his can be stored
     * any more. It goes at once, and Bob's device reads hers and makes his anew over it.
     */
    @Test
    fun `an update beaten to its epoch as it is sent again goes while its lost send is young`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)

        assertNull(bobDevice.sync().failure)

        carolUpdates()
        now += 60.seconds.inWholeMilliseconds

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertEquals(3, server.updates.size)
        assertEquals(3L, server.generation)
        assertEquals(3L, bobDevice.group().keyGeneration)
    }

    /**
     * The `409` naming the epoch the update was built in as it first goes out: nothing went before
     * it, so it is a refusal for its epoch as any, the group read and the update made anew.
     */
    @Test
    fun `an update held back as it first goes out is made anew once the group is read`() = runBlocking<Unit> {
        server.answers += GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = FIRST_KEY_GENERATION)

        assertNull(bobDevice.sync().failure)

        assertTrue(bobDevice.pending.isEmpty())
        assertEquals(2, server.updates.size)
        assertEquals(2L, server.generation)
        assertEquals(2L, bobDevice.group().keyGeneration)
    }

    /**
     * The library refusing to build the update, as it does for good in a group an older client let
     * grow past its bounds: reported once, and due again a day on, not tried at every sync.
     */
    @Test
    fun `an update the library refuses to build is due again a day on`() = runBlocking<Unit> {
        bobDevice.renewLeafInstead = { Result.Error(GroupMembershipError.Crypto) }

        assertEquals(GroupSyncError.Membership(GroupMembershipError.Crypto), bobDevice.sync().failure)

        assertEquals(now + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds, bobDevice.group().leafRenewalDueAt)
        assertEquals(1, bobDevice.renewals)

        assertNull(bobDevice.sync().failure)

        assertEquals(1, bobDevice.renewals)
    }

    /**
     * A member asked for a GroupInfo of the epoch the group is in, which Bob's device publishes:
     * his update, due, waits until nobody is asking, rather than leave that GroupInfo behind.
     */
    @Test
    fun `an update due waits while a member asks for a GroupInfo`() = runBlocking<Unit> {
        server.groupInfoWanted = true

        assertNull(bobDevice.sync().failure)

        assertTrue(server.updates.isEmpty())

        server.groupInfoWanted = false

        assertNull(bobDevice.sync().failure)

        assertEquals(1, server.updates.size)
    }

    /**
     * Erin's leaf holds the key of her last-resort key package: her update waits for no GroupInfo,
     * neither in the pass that joins nor once the server's limit pushed it back, which her device
     * keeps track of until an update of hers is taken; the next one waits as any does.
     */
    @Test
    fun `an update due from a last-resort join waits for no GroupInfo`() = runBlocking<Unit> {
        val erinDevice = Device(client = erin, userUuid = ERIN, mlsGroupId = null)

        server.groupInfoWanted = true
        server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 30)
        erin.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())
        erinDevice.receive(groupMessageOf(uuid = "welcome", senderUuid = ALICE, message = creation.welcome))

        assertNull(erinDevice.sync().failure)

        assertEquals(1, server.updates.size)
        assertTrue(erinDevice.group().isLeafFromLastResort)

        now += 30.seconds.inWholeMilliseconds

        assertNull(erinDevice.sync().failure)

        assertEquals(2, server.updates.size)
        assertEquals(2L, erinDevice.group().keyGeneration)
        assertFalse(erinDevice.group().isLeafFromLastResort)

        erinDevice.dueAt(now)

        assertNull(erinDevice.sync().failure)

        assertEquals(2, server.updates.size)
    }

    /**
     * Carol's two forged additions, which every device refuses: Alice's replacement takes the group
     * back to its second generation, the server listing the third to climb back to, and books the
     * next sync at once, which sends her update there, her leaf due or not. Bob's device takes both.
     */
    @Test
    fun `the owner's device climbs back to the generation its replacement took the group down from`() =
        runBlocking<Unit> {
            bobDevice.dueAt(now + 1.days.inWholeMilliseconds)
            server.stores(commit = carolsForgedAddition(), senderUuid = CAROL, departedMemberUuids = emptyList())
            server.stores(commit = carolsForgedAddition(), senderUuid = CAROL, departedMemberUuids = emptyList())

            assertNull(aliceDevice.sync().failure)

            assertEquals(1, server.replacements.size)
            assertEquals(2L, server.generation)
            assertEquals(3L, server.catchUpEpoch)
            assertTrue(0L in aliceDevice.resends.seconds)
            assertTrue(server.updates.isEmpty())

            assertNull(aliceDevice.sync().failure)

            assertEquals(1, server.updates.size)
            assertEquals(3L, server.generation)
            assertNull(server.catchUpEpoch)
            assertEquals(3L, aliceDevice.group().keyGeneration)

            assertNull(aliceDevice.sync().failure)

            assertEquals(1, server.updates.size)

            assertNull(bobDevice.sync().failure)

            assertEquals(3L, bobDevice.group().keyGeneration)
            assertFalse(bobDevice.group().isAwaitingOwner)
            assertContentEquals(aliceDevice.group().groupKey, bobDevice.group().groupKey)
        }

    /**
     * Carol's forged addition, which Alice's replacement takes back, the server taking it as her
     * device fails to read its MLS state: the replacement stays pending, its resend booked a minute
     * on, and no sync at once, which would run back to back for as long as the failure lasts. Heard
     * taken again once her device can apply it, the next sync is booked at once.
     */
    @Test
    fun `a replacement taken that this device could not apply books no sync at once`() = runBlocking<Unit> {
        server.stores(commit = carolsForgedAddition(), senderUuid = CAROL, departedMemberUuids = emptyList())
        server.onReplace = { aliceStore.failing = setOf(MlsNamespace.GROUP_STATE) }

        aliceDevice.sync()

        assertEquals(1, server.replacements.size)
        assertEquals(MembershipChangeKind.REPLACEMENT, aliceDevice.pending[GROUP]?.kind)
        assertTrue(60L in aliceDevice.resends.seconds)
        assertFalse(0L in aliceDevice.resends.seconds)

        aliceStore.failing = emptySet()
        server.onReplace = {}
        aliceDevice.resends.seconds.clear()

        assertNull(aliceDevice.sync().failure)

        assertEquals(2, server.replacements.size)
        assertTrue(aliceDevice.pending.isEmpty())
        assertEquals(server.generation, aliceDevice.group().keyGeneration)
        assertTrue(0L in aliceDevice.resends.seconds)
    }

    /**
     * A long way to climb back, while a member asks for a GroupInfo: Bob, no owner, sends nothing;
     * Alice's device sends a bounded number of updates a sync, booking the next at once, until the
     * group is there.
     */
    @Test
    fun `a catch-up sends a bounded number of updates a sync whoever asks for a GroupInfo`() =
        runBlocking<Unit> {
            server.catchUpEpoch = FIRST_KEY_GENERATION + 25
            server.groupInfoWanted = true
            bobDevice.dueAt(now + 1.days.inWholeMilliseconds)

            assertNull(bobDevice.sync().failure)

            assertTrue(server.updates.isEmpty())

            for (sent in listOf(10, 20, 25)) {
                aliceDevice.resends.seconds.clear()

                assertNull(aliceDevice.sync().failure)

                assertEquals(sent, server.updates.size)
                assertEquals(FIRST_KEY_GENERATION + sent, aliceDevice.group().keyGeneration)
                assertTrue(0L in aliceDevice.resends.seconds)
            }

            assertNull(server.catchUpEpoch)

            aliceDevice.resends.seconds.clear()

            assertNull(aliceDevice.sync().failure)

            assertEquals(25, server.updates.size)
            assertFalse(0L in aliceDevice.resends.seconds)
        }

    /**
     * The third update of a catch-up over the server's limit: the catch-up stops there, and waits
     * for the limit to lift rather than ask again at the next sync.
     */
    @Test
    fun `a catch-up stops at an update not taken and waits as long as it was pushed back`() =
        runBlocking<Unit> {
            var sent = 0

            server.catchUpEpoch = FIRST_KEY_GENERATION + 5
            server.onUpdate = { if (++sent == 3) server.answers += GroupMembershipAnswer.RateLimited(retryAfterSeconds = 60) }

            assertNull(aliceDevice.sync().failure)

            assertEquals(3, server.updates.size)
            assertEquals(FIRST_KEY_GENERATION + 2, aliceDevice.group().keyGeneration)

            assertNull(aliceDevice.sync().failure)

            assertEquals(3, server.updates.size)

            now += 60.seconds.inWholeMilliseconds

            assertNull(aliceDevice.sync().failure)

            assertEquals(6, server.updates.size)
            assertEquals(FIRST_KEY_GENERATION + 5, aliceDevice.group().keyGeneration)
            assertNull(server.catchUpEpoch)
        }

    /**
     * The first update of a catch-up answered `404`, as by the proxy while the server is redeployed:
     * the catch-up waits a minute, booked, not a day, and the renewal due in two hours stays due
     * then. A minute on, it climbs back.
     */
    @Test
    fun `a 404 to a catch-up update holds that catch-up a minute and pushes back no renewal`() =
        runBlocking<Unit> {
            val dueAt = now + 2.hours.inWholeMilliseconds

            server.catchUpEpoch = FIRST_KEY_GENERATION + 3
            server.isUpdateReleased = false
            aliceDevice.dueAt(dueAt)

            assertNull(aliceDevice.sync().failure)

            assertEquals(1, server.updates.size)
            assertTrue(aliceDevice.pending.isEmpty())
            assertEquals(dueAt, aliceDevice.group().leafRenewalDueAt)
            assertEquals(listOf(60L, CATCH_UP_NOT_FOUND_HOLD.inWholeSeconds), aliceDevice.resends.seconds)

            server.isUpdateReleased = true

            assertNull(aliceDevice.sync().failure)

            assertEquals(1, server.updates.size)

            now += CATCH_UP_NOT_FOUND_HOLD.inWholeMilliseconds

            assertNull(aliceDevice.sync().failure)

            assertEquals(4, server.updates.size)
            assertEquals(FIRST_KEY_GENERATION + 3, aliceDevice.group().keyGeneration)
            assertNull(server.catchUpEpoch)
        }

    /** That [group]'s next renewal falls a period after [renewedAt], give or take its jitter. */
    private fun assertRenewedAt(group: GroupEntity, renewedAt: Long) {
        val dueAt = assertNotNull(group.leafRenewalDueAt)
        val period = LEAF_RENEWAL_PERIOD.inWholeMilliseconds
        val jitter = LEAF_RENEWAL_JITTER.inWholeMilliseconds

        assertTrue(dueAt in renewedAt + period - jitter..renewedAt + period + jitter, "Due at $dueAt.")
    }

    /** Has Carol's device renew her leaf, built at the epoch it is at, and the server take it ahead of anybody's. */
    private suspend fun carolUpdates() {
        val commit = carol.updateIn(mlsGroupId = carolGroupId)

        carol.applyPendingCommitIn(mlsGroupId = carolGroupId, groupUuid = GROUP)
        server.stores(commit = commit, senderUuid = CAROL, departedMemberUuids = emptyList())
    }

    /** Has Alice's device renew her leaf, and the server take it, as Alice's own sync would. */
    private suspend fun aliceUpdates() {
        val commit = alice.updateIn(mlsGroupId = creation.mlsGroupId)

        alice.applyPendingCommitIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)
        server.stores(commit = commit, senderUuid = ALICE, departedMemberUuids = emptyList())
    }

    /** Has [client] join Alice's group from its Welcome, and returns their copy of it. */
    private fun joined(client: MlsClient): ByteArray = client.joinGroup(
        welcome = creation.welcome,
        expectedGroupUuid = GROUP,
        expectedMembers = listOf(ALICE, BOB, CAROL, DAVE, ERIN) - client.userUuid(),
        pinMembers = false,
    ).mlsGroupId

    /** Carol's application message handing over [profileKey], the key to her profile, in the epoch her device is at. */
    private suspend fun carolPost(profileKey: ByteArray = generateSymmetricEncryptionKey()): ByteArray =
        carol.encryptApplicationMessage(
            mlsGroupId = carolGroupId,
            payload = ProfileKeyUpdate(profileEncryptionKey = profileKey).serialize(),
        )

    /**
     * The Commit adding Mallory built on Carol's copy, which no member's device takes but from the
     * creator, discarded there once built, so that another can be.
     */
    private suspend fun carolsForgedAddition(): ByteArray {
        val commit = carol.loadGroup(mlsGroupId = carolGroupId).use { group ->
            group.addMembers(invitees = listOf(mallory.inviteeKeyPackage()), welcomePayload = null).commit
        }

        carol.discardPendingCommitIn(mlsGroupId = carolGroupId)

        return commit
    }

    /**
     * The server as the API holds a group: its current members, those departed, its epoch, and the
     * messages it stores for each member, every Commit for the epoch it is at alone, see
     * [GroupMembershipAnswer.KeyGenerationNotCurrent].
     */
    private inner class Server {
        val members = mutableListOf(ALICE, BOB, CAROL, DAVE, ERIN)
        val departed = mutableListOf<DepartedMemberDto>()
        var generation = FIRST_KEY_GENERATION

        /** What the server answers a Commit next, one after the other, before taking it. */
        val answers = mutableListOf<GroupMembershipAnswer>()

        /** Whether the server takes updates at all, answering `404` to every one otherwise. */
        var isUpdateReleased = true

        /** What runs as an update comes in, before it is held to the epoch. */
        var onUpdate: suspend () -> Unit = {}

        /** What runs as a replacement comes in, before anything else. */
        var onReplace: () -> Unit = {}

        /** Whether the answer to the next update the server takes is lost on the way back. */
        var losesAnswer = false

        /**
         * Whether the next update is held up on its way in, answered as lost, and stored only once
         * a test has it be, see [storeHeldBack], as a request still under way on the server would.
         */
        var holdsBackNextUpdate = false

        /** Whether another member asked for a GroupInfo of the epoch the group is in, see [GroupDto.groupInfoWanted]. */
        var groupInfoWanted = false

        /**
         * The generation the owner's replacement took the group down from, until a Commit stored
         * brings it back there, see [GroupDto.catchUpEpoch].
         */
        var catchUpEpoch: Long? = null

        /** Alice's other groups Bob is in, listed as they are, taking no update. */
        val otherGroups = mutableListOf<GroupDto>()

        val updates = mutableListOf<SelfUpdateBody>()
        val departedRemovals = mutableListOf<RemoveDepartedMembersBody>()
        val removals = mutableListOf<RemoveGroupMembersBody>()
        val replacements = mutableListOf<ReplaceGroupCommitBody>()

        private val updaters = mutableMapOf<String, String>()
        private val nonces = mutableSetOf<String>()
        private var heldBack: SelfUpdateBody? = null
        private val messages = mutableListOf<Pair<String, ByteArray>>()
        private val devices = mutableListOf<Device>()
        private var messageCount = 0

        fun register(device: Device) {
            devices += device
        }

        /** Has [userUuid] leave the group. */
        fun departs(userUuid: String) {
            members -= userUuid
            departed += DepartedMemberDto(userUuid = userUuid, leftAt = CAROL_LEFT_AT)
        }

        /** Whether [update] came from [userUuid]. */
        fun isFrom(update: SelfUpdateBody, userUuid: String) = updaters[update.nonce] == userUuid

        /** The UUID of the message the server stored [commit] in. */
        fun messageUuidOf(commit: ByteArray): String = messages.first { it.second contentEquals commit }.first

        /**
         * Stores [commit] from [senderUuid] for every current member but them, as removing
         * [departedMemberUuids] for having departed, and takes the group one epoch further.
         */
        fun stores(commit: ByteArray, senderUuid: String, departedMemberUuids: List<String>) {
            val uuid = "m${++messageCount}"

            messages += uuid to commit
            generation += 1

            if (catchUpEpoch?.let { generation >= it } == true) catchUpEpoch = null

            devices.filter { it.userUuid != senderUuid && it.userUuid in members }.forEach { device ->
                device.receive(
                    groupMessageOf(
                        uuid = uuid,
                        senderUuid = senderUuid,
                        message = commit,
                        departedMemberUuids = departedMemberUuids,
                    ),
                )
            }
        }

        /**
         * An update from [senderUuid] to the group [groupUuid], stored with nobody departed: a `404`
         * ahead of everything to one no longer a member, or from a server that takes none, as the
         * API does.
         */
        suspend fun selfUpdate(groupUuid: String, senderUuid: String, body: SelfUpdateBody): GroupMembershipAnswer {
            updates += body
            updaters[body.nonce] = senderUuid
            onUpdate()

            if (!isUpdateReleased || senderUuid !in members) return GroupMembershipAnswer.Failed(error = NetworkError.NOT_FOUND)

            check(groupUuid == GROUP) { "Only the group takes updates here." }

            if (holdsBackNextUpdate) {
                holdsBackNextUpdate = false
                heldBack = body

                return GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)
            }

            val answer = taken(nonce = body.nonce, commitMessage = body.commitMessage) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())

                GroupMembershipAnswer.Made
            }

            if (answer == GroupMembershipAnswer.Made && losesAnswer) {
                losesAnswer = false

                return GroupMembershipAnswer.Failed(error = NetworkError.REQUEST_TIMEOUT)
            }

            return answer
        }

        /** Stores the update held up on its way in, see [holdsBackNextUpdate], as the request still under way does at last. */
        fun storeHeldBack() {
            val body = checkNotNull(heldBack)
            val commit = Base64.Default.decode(body.commitMessage)

            heldBack = null

            check(commitEpochOf(commit) == generation)

            stores(commit = commit, senderUuid = updaters.getValue(body.nonce), departedMemberUuids = emptyList())
            nonces += body.nonce
        }

        /** A departed removal from [senderUuid], of members the server lists as departed. */
        suspend fun removeDeparted(senderUuid: String, body: RemoveDepartedMembersBody): GroupMembershipAnswer {
            departedRemovals += body

            return taken(nonce = body.nonce, commitMessage = body.commitMessage) {
                stores(
                    commit = Base64.Default.decode(body.commitMessage),
                    senderUuid = senderUuid,
                    departedMemberUuids = body.removedMemberUuids,
                )
                departed.removeAll { it.userUuid in body.removedMemberUuids }

                GroupMembershipAnswer.Made
            }
        }

        /** Alice's removal of members by hand, for every current member, those it removes included. */
        suspend fun remove(body: RemoveGroupMembersBody): GroupMembershipAnswer {
            removals += body

            return taken(nonce = body.nonce, commitMessage = body.commitMessage) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = ALICE, departedMemberUuids = emptyList())
                members -= body.removedMemberUuids.toSet()

                GroupMembershipAnswer.Made
            }
        }

        /**
         * The owner's replacement: every Commit from the epoch it names on is undone, and its own
         * stored in their place, for the epoch after it, the generation the group had reached kept
         * for the owner's device to climb back to should that be higher, see [catchUpEpoch]. A
         * resend of one it took is answered so, changing nothing.
         */
        suspend fun replace(body: ReplaceGroupCommitBody): GroupMembershipAnswer {
            replacements += body
            onReplace()

            if (body.nonce in nonces) return GroupMembershipAnswer.AlreadyMade

            val reached = generation

            generation = body.replacesEpoch
            members -= body.removedMemberUuids.toSet()

            return taken(nonce = body.nonce, commitMessage = body.commitMessage) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = ALICE, departedMemberUuids = emptyList())

                if (reached > generation) catchUpEpoch = maxOf(catchUpEpoch ?: 0, reached)

                GroupMembershipAnswer.Made
            }
        }

        /**
         * What the server answers a Commit, [commitMessage], named by [nonce]: a resend's `409` ahead of
         * everything, the JSON `409` naming its epoch when it is not built in the group's, else what
         * [take] makes of it, unless a test has it answer otherwise first.
         */
        private suspend fun taken(
            nonce: String,
            commitMessage: String,
            take: suspend () -> GroupMembershipAnswer,
        ): GroupMembershipAnswer {
            if (nonce in nonces) return GroupMembershipAnswer.AlreadyMade

            answers.removeFirstOrNull()?.let { return it }

            if (commitEpochOf(Base64.Default.decode(commitMessage)) != generation) {
                return GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = generation)
            }

            return take().also { answer -> if (answer == GroupMembershipAnswer.Made) nonces += nonce }
        }

        /** The group as the server lists it to its current members, and Alice's other groups to Bob. */
        fun listing(userUuid: String): List<GroupDto> {
            val others = otherGroups.filter { other -> other.members.any { it.userUuid == userUuid } }

            if (userUuid !in members) return others

            return listOf(
                listedGroupOf(
                    uuid = GROUP,
                    ownerUuid = ALICE,
                    version = FIELDS.sealedAs(creator = alice, groupKey = firstKey, groupUuid = GROUP),
                    memberUuids = members.toList(),
                    keyGeneration = generation,
                    departed = departed.toList(),
                ).copy(groupInfoWanted = groupInfoWanted, catchUpEpoch = catchUpEpoch),
            ) + others
        }
    }

    /**
     * One member's device, holding the group as joined, its MLS state in [mlsGroupId], at the epoch
     * the creation left it at, its leaf due to be renewed at [leafRenewalDueAt], or none yet when
     * null, with the group sync, changer and sender every device runs.
     */
    private inner class Device(
        val client: MlsClient,
        val userUuid: String,
        mlsGroupId: ByteArray?,
        leafRenewalDueAt: Long? = now + 3.days.inWholeMilliseconds,
    ) {
        val groups = mlsGroupId?.let { mutableMapOf(GROUP to heldGroup(mlsGroupId = it, leafRenewalDueAt = leafRenewalDueAt)) }
            ?: mutableMapOf()
        val members = mlsGroupId?.let { mutableMapOf(GROUP to rowsOf(ALICE, BOB, CAROL, DAVE, ERIN).toList()) }
            ?: mutableMapOf()

        /** The changes waiting on the server, and those to be made again, see [PendingMembershipChangeEntity.isOutdated]. */
        val pending = mutableMapOf<String, PendingMembershipChangeEntity>()
        val outdated = mutableMapOf<String, PendingMembershipChangeEntity>()

        /** The groups rejoined after a log-out that no member confirmed yet, see `RejoinConfirmationEntity`. */
        val confirmations = mutableSetOf<String>()
        val ownerKeys = mutableMapOf<String, ByteArray>()
        val resends = ResendsBooked()
        val keyCopies = ServerKeyCopies()

        /** What builds the user's update in place of the changer, when a test stands one in. */
        var renewLeafInstead: (suspend (groupUuid: String) -> Result<MembershipChangeOutcome, GroupMembershipError>)? = null

        /** How many times the sync set out to renew the user's leaf. */
        var renewals = 0

        /** What waits for the device, and what it acknowledged, in order. */
        private val waiting = mutableListOf<GroupMessageDto>()
        val acknowledged = mutableListOf<String>()

        init {
            server.register(this)
        }

        private val sender = GroupMembershipSender(
            addMembers = { _, _ -> error("Nobody adds anybody here.") },
            removeMembers = { _, body -> server.remove(body = body) },
            removeDeparted = { _, body -> server.removeDeparted(senderUuid = userUuid, body = body) },
            replaceCommit = { _, body -> server.replace(body = body) },
            rejoin = { _, _ -> error("Nobody rejoins anything here.") },
            selfUpdate = { groupUuid, body -> server.selfUpdate(groupUuid = groupUuid, senderUuid = userUuid, body = body) },
            group = { groups[it] },
            listPending = { pending.values + outdated.values },
            dropPending = { pending.remove(it) },
            markOutdated = { groupUuid ->
                outdated[groupUuid] = checkNotNull(pending.remove(groupUuid)).copy(isOutdated = true)
            },
            dropOutdated = { outdated.remove(it) },
            forgetRejoin = { error("Nobody rejoins anything here.") },
            markSent = { groupUuid, sentAt -> pending[groupUuid]?.let { pending[groupUuid] = it.copy(sentAt = sentAt) } },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = {},
            rebuildWakeList = {},
            takeCommittedKey = { key, dueAt ->
                groups[key.groupUuid] = groups.getValue(key.groupUuid)
                    .with(key = key, isBackedUp = true, leafRenewalDueAt = dueAt, isLeafFromLastResort = false)
                pending.remove(key.groupUuid)
            },
            deferLeafRenewal = ::deferTo,
            client = { Result.Success(client) },
            receiveAccountDeletions = {},
            resendScheduler = resends,
            now = { now },
        )

        private val changer = GroupMembershipChanger(
            userUuid = { userUuid },
            restoreContacts = { Result.Success(Unit) },
            contacts = { listOf(ALICE, BOB, CAROL, DAVE, ERIN) - userUuid },
            blocked = { emptyList() },
            client = { Result.Success(client) },
            keyCopySealer = keyCopies::readSealer,
            consumeKeyPackage = { error("Nobody adds anybody here.") },
            group = { groups[it] },
            hasPendingChange = { it in pending || it in outdated },
            savePending = { change -> pending[change.groupUuid] = change },
            outdatedChanges = { outdated.values.toList() },
            dropOutdated = { outdated.remove(it) },
            bookResend = sender::bookResend,
            send = sender::send,
            ownProfileKey = { null },
            contactProfileKey = { null },
            learnedProfileKey = { null },
            oweProfileKey = {},
            syncGroups = { error("No change asked for here is refused for its epoch.") },
        )

        private val groupSync = GroupSync(
            userUuid = { userUuid },
            resendPending = { Result.Success(Unit) },
            resendMembershipChanges = sender::resendPending,
            openKeyCopies = { Result.Success(emptyMap()) },
            putUpKeyCopies = { Result.Success(Unit) },
            restoreContacts = { Result.Success(Unit) },
            listGroups = { Result.Success(server.listing(userUuid = userUuid)) },
            storedGroups = { groups.values.toList() },
            declinedGroups = { emptyList() },
            listMessages = { groupUuid ->
                Result.Success(ListGroupMessagesResponse(messages = if (groupUuid == GROUP) waiting.toList() else emptyList()))
            },
            acknowledge = { _, messageUuids ->
                acknowledged += messageUuids
                waiting.removeAll { it.uuid in messageUuids }
                Result.Success(Unit)
            },
            leave = { error("Nobody declines anything here.") },
            keyLinks = { Result.Success(emptyList()) },
            isUnblockedContact = { true },
            client = { Result.Success(client) },
            save = { group, groupMembers, _, _ ->
                groups[group.uuid] = group
                members[group.uuid] = groupMembers
            },
            memberUuidsOf = { groupUuid -> members[groupUuid].orEmpty().map { it.userUuid } },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = {},
            takeKeys = { groupUuid, keys ->
                groups[groupUuid] = groups.getValue(groupUuid).with(key = keys.maxBy { it.generation }, isBackedUp = false)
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
            checkKeyLinks = { Result.Success(Unit) },
            requestRejoin = { Result.Success(Unit) },
            rejoinRestored = { _, _ -> GroupRejoinPass(pending = emptySet(), unanswered = emptySet(), failure = null) },
            publishGroupInfos = { _, _ -> Result.Success(Unit) },
            recordMissingSignatureKeys = {},
            fullName = { null },
            fullNameEvenIfHidden = { null },
            hasPendingChange = { it in pending },
            hasPendingCreation = { false },
            markDeleted = { error("Nobody deletes a group here.") },
            isBlocked = { false },
            setHandedProfileKey = { _, _ -> },
            rejoinConfirmation = { groupUuid ->
                if (groupUuid in confirmations) RejoinConfirmationEntity(groupUuid = groupUuid, confirmerUuids = ALICE) else null
            },
            takeOwnerKey = { owner, profileEncryptionKey, _, _ -> ownerKeys[owner] = profileEncryptionKey },
            fillGap = { _, _ -> },
            restoreMemberProfiles = { Result.Success(Unit) },
            readMemberNames = { Result.Success(Unit) },
            backUpMemberProfiles = { Result.Success(Unit) },
            handOutProfileKey = { Result.Success(Unit) },
            renewLeaf = { groupUuid ->
                renewals += 1
                renewLeafInstead?.invoke(groupUuid) ?: changer.renewLeafUnderGroupsLock(groupUuid)
            },
            setLeafRenewalDue = ::deferTo,
            settleUnreleased = sender::settleUnreleased,
            rebuildWakeList = {},
            now = { now },
            resendScheduler = resends,
        )

        suspend fun sync() = groupSync.sync(contactsTakenIn = true)

        /** Has the user remove [userUuid] from the group by hand, as its settings do. */
        suspend fun remove(userUuid: String) = changer.remove(groupUuid = GROUP, userUuids = setOf(userUuid))

        fun receive(message: GroupMessageDto) {
            waiting += message
        }

        /** Has the user's leaf in the group due to be renewed at [leafRenewalDueAt], or none recorded when null. */
        fun dueAt(leafRenewalDueAt: Long?) {
            groups[GROUP] = group().with(leafRenewalDueAt = leafRenewalDueAt)
        }

        /** Records the user's leaf in the group [groupUuid] as due at [leafRenewalDueAt], as `GroupDao.setLeafRenewalDueAt` does. */
        private fun deferTo(groupUuid: String, leafRenewalDueAt: Long) {
            groups[groupUuid] = groups.getValue(groupUuid).with(leafRenewalDueAt = leafRenewalDueAt)
        }

        fun group(groupUuid: String = GROUP) = groups.getValue(groupUuid)

        /**
         * Holds another of Alice's groups, [groupUuid], with Bob alone, its MLS state in [mlsGroupId], at
         * its first epoch, whose key is [groupKey], the user's leaf there due at [leafRenewalDueAt].
         */
        fun holds(groupUuid: String, mlsGroupId: ByteArray, groupKey: ByteArray, leafRenewalDueAt: Long) {
            groups[groupUuid] = heldGroup(mlsGroupId = mlsGroupId, leafRenewalDueAt = leafRenewalDueAt, groupUuid = groupUuid, groupKey = groupKey)
            members[groupUuid] = listOf(ALICE, BOB).map { GroupMemberEntity(userUuid = it, groupUuid = groupUuid, isAdmin = it == ALICE) }
        }

        fun memberRows() = members.getValue(GROUP).toSet()

        /** The group as this device holds it once joined, at the epoch the creation left it at. */
        private fun heldGroup(
            mlsGroupId: ByteArray,
            leafRenewalDueAt: Long?,
            groupUuid: String = GROUP,
            groupKey: ByteArray = firstKey,
        ) = GroupEntity(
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
            leafRenewalDueAt = leafRenewalDueAt,
        )
    }
}

private fun rowsOf(vararg userUuids: String) =
    userUuids.mapTo(HashSet()) { GroupMemberEntity(userUuid = it, groupUuid = GROUP, isAdmin = it == ALICE) }

private fun GroupEntity.with(
    key: GroupKeyEntity? = null,
    isBackedUp: Boolean = this.isBackedUp,
    isAwaitingOwner: Boolean = this.isAwaitingOwner,
    isLeft: Boolean = this.isLeft,
    leafRenewalDueAt: Long? = this.leafRenewalDueAt,
    isLeafFromLastResort: Boolean = this.isLeafFromLastResort,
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
    hasTakenInExpenses = hasTakenInExpenses,
    isAwaitingOwner = isAwaitingOwner,
    isDeleted = isDeleted,
    leafRenewalDueAt = leafRenewalDueAt,
    isLeafFromLastResort = isLeafFromLastResort,
)
