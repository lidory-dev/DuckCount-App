package channel

import androidx.room.Room
import androidx.room.useReaderConnection
import authenticationUtils.SessionExpiry
import contact.ContactSyncError
import androidx.sqlite.driver.NativeSQLiteDriver
import database.AppDatabase
import database.data.local.entity.ChannelKeyAlertEntity
import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.GroupKeyAlertEntity
import database.data.local.entity.IdentityConflictEntity
import database.data.local.entity.OutgoingContactRequestEntity
import database.data.remote.ChannelCommitAnswer
import database.data.remote.DirectMessageDto
import database.data.remote.ListDirectMessagesResponse
import database.data.remote.MessageLimitScope
import database.data.remote.SendDirectMessageBody
import group.KeyAlertError
import group.KeyChangeAnnouncements
import group.KeyToVerify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import message.DirectMessageEnvelope
import message.DirectMessageHandler
import message.DirectMessageHandling
import message.DirectMessageSender
import message.DirectSendError
import message.DirectMessageSync
import message.DirectMessageSyncError
import message.ResendsBooked
import mls.ChannelMessageReading
import mls.InMemoryMlsStore
import mls.InMemoryPinCopyStore
import mls.KeyPackageApi
import mls.MlsIdentityRepository
import mls.commitEpochOf
import mls.createGroupWith
import mls.encryptApplicationMessage
import mls.holdsGroup
import mls.inviteeKeyPackage
import mls.isRejoinCommit
import mls.joinGroupFrom
import mls.readChannelMessage
import mls.rejoinGroupInfoIn
import mls.rejoinGroupOf
import mls.rosterOf
import networking.DuckCountClient
import networking.UpdateRequirement
import push.WakeList
import uniffi.lib_duckcount.MlsClient
import util.NetworkError
import util.Result
import util.nowEpochMilliseconds
import vault.VaultApi
import vault.VaultError
import vault.VaultRepository
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val DAVE = "44444444-4444-4444-4444-444444444444"
private const val MALLORY = "77777777-7777-7777-7777-777777777777"

private const val GROUP = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val OTHER_GROUP = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val THIRD_GROUP = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

/**
 * What the direct-message syncs of Alice and Bob make of the updates of their own leaves in the
 * channel they share, see [ChannelLeafRenewal]: each sends one when due, as a direct message the
 * other's device takes as it reads the channel, and acts on what the server answers.
 *
 * Alice built the channel from a key package of Bob's, and Bob joined it from her Welcome, pinning
 * each other, as a channel between contacts is. Every MLS client is the library itself, each
 * device's database an in-memory one, recorded and read in by [DirectChannelRepository], and the
 * server stood in for by [Server], which keeps one Commit for each channel and epoch as the API
 * does. Where a test pins Mallory's key for Bob on Alice's device, his updates there raise a
 * key-change alert, which [ChannelKeyAlerts] settles.
 */
class ChannelLeafRenewalTest {

    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = InMemoryMlsStore())
    private val bob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 2 }, store = InMemoryMlsStore())
    private val mallory = MlsClient(userUuid = MALLORY, secret = ByteArray(32) { 7 }, store = InMemoryMlsStore())

    private val creation = runBlocking { alice.createGroupWith(invitee = bob.inviteeKeyPackage()) }

    private val channel: ByteArray = creation.mlsGroupId

    init {
        runBlocking {
            val joined = bob.joinGroupFrom(welcome = creation.welcome, peerUuid = ALICE, pinPeer = true)

            assertContentEquals(channel, joined.mlsGroupId)
            assertFalse(joined.isFromLastResort)
        }
    }

    /** The epoch the channel starts at, once Bob is in it. */
    private val firstEpoch = runBlocking { alice.rosterOf(mlsGroupId = channel).epoch }

    private val server = Server()

    /** The time on both devices, in milliseconds since the epoch, unless a test moves it. */
    private var now = 1_800_000_000_000L

    private val databases = mutableListOf<AppDatabase>()

    private val aliceDevice = Device(client = alice, peerUuid = BOB)
    private val bobDevice = Device(client = bob, peerUuid = ALICE)

    @AfterTest
    fun closeDatabases() {
        databases.forEach { it.close() }
    }

    /** Bob's leaf due: his update goes out, Alice's device takes it, and the two read on in its epoch. */
    @Test
    fun `a peer's update is taken and the channel reads on`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)
        bobDevice.holdChannel(dueAt = now)

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        val update = server.commits().single()

        assertEquals(BOB, update.sender)
        assertEquals(firstEpoch, commitEpochOf(update.message))
        assertEquals(firstEpoch + 1, bob.rosterOf(mlsGroupId = channel).epoch)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
        assertTrue(update.uuid in aliceDevice.acknowledged)
        assertTrue(aliceDevice.offered.isEmpty())
        assertEquals(firstEpoch + 1, aliceDevice.channel().peerEpoch)

        // Hers is not due yet.
        assertEquals(1, server.commits().size)

        bobDevice.send(text = "after Bob's update")
        aliceDevice.send(text = "after Bob's update too")

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertIs<Result.Success<Unit>>(bobDevice.sync())

        assertEquals(listOf("after Bob's update"), aliceDevice.offered)
        assertEquals(listOf("after Bob's update too"), bobDevice.offered)
    }

    /**
     * Alice's leaf due: her update goes out, the server stores it, and her device applies it, its
     * next due a period on. Due again and again with Bob silent, her updates take the channel two
     * epochs past where he was read, and no further until he is read again.
     */
    @Test
    fun `the user's update due is sent and applied once the server stores it`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        val update = server.commits().single()

        assertEquals(ALICE, update.sender)
        assertEquals(firstEpoch, commitEpochOf(update.message))

        val roster = alice.rosterOf(mlsGroupId = channel)

        assertEquals(firstEpoch + 1, roster.epoch)
        assertFalse(roster.hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertRenewedAt(aliceDevice.channel(), renewedAt = now)
        assertEquals(firstEpoch, aliceDevice.channel().peerEpoch)

        // Booked for the next one, due a period on, give or take.
        val booked = aliceDevice.booked.seconds.last()

        assertTrue(booked in 6.days.inWholeSeconds..8.days.inWholeSeconds, "$booked")

        aliceDevice.dueAt(now)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(2, server.commits().size)
        assertEquals(firstEpoch + MAX_EPOCHS_AHEAD_OF_PEER, alice.rosterOf(mlsGroupId = channel).epoch)

        // Due once more, but Bob has not been read since he took them.
        aliceDevice.dueAt(now)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(2, server.commits().size)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertEquals(firstEpoch + 2, bob.rosterOf(mlsGroupId = channel).epoch)

        bobDevice.send(text = "read in the new epoch")

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf("read in the new epoch"), aliceDevice.offered)
        assertEquals(3, server.commits().size)
        assertEquals(firstEpoch + 3, alice.rosterOf(mlsGroupId = channel).epoch)
    }

    /**
     * Bob's update is stored, its answer lost: his device keeps it, and goes on sending in the epoch
     * before it. Alice takes it, and her updates then take the channel two epochs past it, three
     * past where Bob sends, and no further: what he sends still opens, the library keeping exactly
     * the three epochs before the one a group is in. Once his update is answered, the two are in step.
     */
    @Test
    fun `the user's updates go no further than what a peer whose update is unanswered sends opens in`() =
        runBlocking<Unit> {
            aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)
            bobDevice.holdChannel(dueAt = now)

            server.losesAnswersTo = BOB

            assertIs<Result.Error<DirectMessageSyncError>>(bobDevice.sync())
            assertTrue(bob.rosterOf(mlsGroupId = channel).hasPendingCommit)

            assertIs<Result.Success<Unit>>(aliceDevice.sync())
            assertEquals(firstEpoch + 1, aliceDevice.channel().peerEpoch)

            repeat(3) {
                aliceDevice.dueAt(now)

                assertIs<Result.Success<Unit>>(aliceDevice.sync())
            }

            assertEquals(2, server.commits().count { it.sender == ALICE })
            assertEquals(firstEpoch + 1 + MAX_EPOCHS_AHEAD_OF_PEER, alice.rosterOf(mlsGroupId = channel).epoch)
            assertEquals(firstEpoch, bob.rosterOf(mlsGroupId = channel).epoch)

            bobDevice.send(text = "before my update is answered")

            assertIs<Result.Success<Unit>>(aliceDevice.sync())
            assertEquals(listOf("before my update is answered"), aliceDevice.offered)

            server.losesAnswersTo = null

            assertIs<Result.Success<Unit>>(bobDevice.sync())
            assertEquals(firstEpoch + 3, bob.rosterOf(mlsGroupId = channel).epoch)

            aliceDevice.send(text = "in step")

            assertIs<Result.Success<Unit>>(bobDevice.sync())
            assertEquals(listOf("in step"), bobDevice.offered)
        }

    /**
     * Bob's update reaches the server as Alice's is on its way, after she read what waited for her:
     * hers is refused for its epoch, dropped, and his read, then hers made once more over it.
     */
    @Test
    fun `on 409 the pending update is dropped and the peer's read`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)

        server.beforeNextCommitFrom[ALICE] = { assertIs<Result.Success<Unit>>(bobDevice.sync()) }

        val pass = aliceDevice.sync()

        assertIs<Result.Success<Unit>>(pass)

        val (bobs, alices) = server.commits()

        assertEquals(BOB, bobs.sender)
        assertEquals(firstEpoch, commitEpochOf(bobs.message))
        assertEquals(ALICE, alices.sender)
        assertEquals(firstEpoch + 1, commitEpochOf(alices.message))
        assertEquals(listOf(ChannelCommitAnswer.Taken, ChannelCommitAnswer.Stored), server.answersTo(ALICE))

        assertTrue(bobs.uuid in aliceDevice.acknowledged)

        val roster = alice.rosterOf(mlsGroupId = channel)

        assertEquals(firstEpoch + 2, roster.epoch)
        assertFalse(roster.hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertRenewedAt(aliceDevice.channel(), renewedAt = now)

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        assertEquals(firstEpoch + 2, bob.rosterOf(mlsGroupId = channel).epoch)

        aliceDevice.send(text = "in step")

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertEquals(listOf("in step"), bobDevice.offered)
    }

    /**
     * Refused for its epoch once more, made over the peer's update, Bob having renewed his leaf again
     * meanwhile: the channel is left for a day.
     */
    @Test
    fun `an update refused again over the peer's is left for a day`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)

        server.beforeNextCommitFrom[ALICE] = {
            assertIs<Result.Success<Unit>>(bobDevice.sync())

            server.beforeNextCommitFrom[ALICE] = {
                aliceDevice.send(text = "in between")
                bobDevice.dueAt(now)

                assertIs<Result.Success<Unit>>(bobDevice.sync())
            }
        }

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf(ChannelCommitAnswer.Taken, ChannelCommitAnswer.Taken), server.answersTo(ALICE))
        assertEquals(listOf(BOB, BOB), server.commits().map { it.sender })
        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertEquals(now + 1.days.inWholeMilliseconds, aliceDevice.channel().leafRenewalDueAt)
    }

    /**
     * The server stores Alice's update and its answer is lost, twice: her device keeps it and reads
     * nothing of Bob's meanwhile, who took it and sent in the epoch it leads to. Sent again, the
     * server answers it as stored, and her device applies it and reads Bob's message.
     */
    @Test
    fun `an update whose answer was lost is sent again and applied`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        server.losesAnswersTo = ALICE

        assertEquals(
            DirectMessageSyncError.Network(NetworkError.REQUEST_TIMEOUT),
            assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync()).error,
        )

        val update = server.commits().single()

        assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        val pending = assertNotNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))

        assertContentEquals(update.message, pending.commitMessage)
        assertEquals(60L, aliceDevice.booked.seconds.last())

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertEquals(firstEpoch + 1, bob.rosterOf(mlsGroupId = channel).epoch)

        val bobsMessage = bobDevice.send(text = "after Alice's update")

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())

        // Left where it was, unread: it is of an epoch her device has not reached.
        assertTrue(aliceDevice.offered.isEmpty())
        assertFalse(bobsMessage.uuid in aliceDevice.acknowledged)
        assertTrue(server.waitingFor(ALICE).any { it.uuid == bobsMessage.uuid })
        assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)

        server.losesAnswersTo = null

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        val roster = alice.rosterOf(mlsGroupId = channel)

        assertEquals(firstEpoch + 1, roster.epoch)
        assertFalse(roster.hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertRenewedAt(aliceDevice.channel(), renewedAt = now)
        assertEquals(listOf("after Alice's update"), aliceDevice.offered)

        // Stored once, however many times it was sent.
        assertEquals(1, server.commits().size)
        assertEquals(3, server.answersTo(ALICE).size)
    }

    /**
     * The server stores Alice's update and its answer is lost, and her device goes unsynced for weeks,
     * while Bob takes it and renews his own leaf over it. Sent again at last, it is answered as stored
     * all the same, the server keeping each sender's latest Commit: her device applies it, then reads
     * Bob's update and what he sent after it.
     */
    @Test
    fun `an update whose answer was lost is applied however late it is sent again`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)

        server.losesAnswersTo = ALICE

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        val (alices, bobs) = server.commits()

        assertEquals(ALICE, alices.sender)
        assertEquals(BOB, bobs.sender)
        assertEquals(firstEpoch + 1, commitEpochOf(bobs.message))
        assertEquals(firstEpoch + 2, bob.rosterOf(mlsGroupId = channel).epoch)

        bobDevice.send(text = "after both updates")

        server.losesAnswersTo = null
        now += 40.days.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf(ChannelCommitAnswer.Stored, ChannelCommitAnswer.Stored), server.answersTo(ALICE))
        assertEquals(firstEpoch + 2, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertEquals(listOf("after both updates"), aliceDevice.offered)
        assertEquals(2, server.commits().size)
    }

    /**
     * The server stores Alice's update and its answer is lost, then something on the way answers its
     * resends a plain `404`, which says nothing of the first: her device keeps it, reads nothing of
     * Bob's, who took it, and sends it again only once a wait is over, twice as long after each. Once
     * a resend gets through, the server answers it as stored, and her device applies it and reads
     * Bob's message.
     */
    @Test
    fun `an update whose resend is answered a plain 404 is kept until the server answers`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        server.losesAnswersTo = ALICE

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())

        val update = server.commits().single()

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertEquals(firstEpoch + 1, bob.rosterOf(mlsGroupId = channel).epoch)

        val bobsMessage = bobDevice.send(text = "after Alice's update")

        server.losesAnswersTo = null
        server.answersNotFoundTo = ALICE
        now += 1.minutes.inWholeMilliseconds

        assertEquals(
            DirectMessageSyncError.Network(NetworkError.NOT_FOUND),
            assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync()).error,
        )

        val pending = assertNotNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))

        assertContentEquals(update.message, pending.commitMessage)
        assertEquals(now + 10.minutes.inWholeMilliseconds, pending.resendAt)
        assertEquals(10.minutes.inWholeSeconds, aliceDevice.booked.seconds.last())
        assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        assertTrue(aliceDevice.offered.isEmpty())
        assertFalse(bobsMessage.uuid in aliceDevice.acknowledged)
        assertTrue(server.waitingFor(ALICE).any { it.uuid == bobsMessage.uuid })

        val tries = server.triesFrom(ALICE)

        now += 5.minutes.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(tries, server.triesFrom(ALICE))
        assertEquals(5.minutes.inWholeSeconds, aliceDevice.booked.seconds.last())
        assertTrue(aliceDevice.offered.isEmpty())
        assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)

        now += 5.minutes.inWholeMilliseconds

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())
        assertEquals(tries + 1, server.triesFrom(ALICE))
        assertEquals(20.minutes.inWholeSeconds, aliceDevice.booked.seconds.last())
        assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)

        server.answersNotFoundTo = null
        now += 20.minutes.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        val roster = alice.rosterOf(mlsGroupId = channel)

        assertEquals(firstEpoch + 1, roster.epoch)
        assertFalse(roster.hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertRenewedAt(aliceDevice.channel(), renewedAt = now)
        assertEquals(listOf("after Alice's update"), aliceDevice.offered)
        assertEquals(1, server.commits().size)
    }

    /**
     * Alice's update is held for ten minutes once its resend was answered a plain `404`, then her
     * clock is set back a month: a wait that long is none her device gave, so the update is sent
     * again at the next sync, applied once the server answers it as stored, and Bob's message read,
     * rather than both held for a month.
     */
    @Test
    fun `an update held after a plain 404 goes again once the clock is set back`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        server.losesAnswersTo = ALICE

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())
        assertIs<Result.Success<Unit>>(bobDevice.sync())

        val bobsMessage = bobDevice.send(text = "after Alice's update")

        server.losesAnswersTo = null
        server.answersNotFoundTo = ALICE

        assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())
        assertEquals(
            now + 10.minutes.inWholeMilliseconds,
            aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB)?.resendAt,
        )

        val tries = server.triesFrom(ALICE)

        server.answersNotFoundTo = null
        now -= 30.days.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(tries + 1, server.triesFrom(ALICE))
        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertEquals(listOf("after Alice's update"), aliceDevice.offered)
        assertTrue(bobsMessage.uuid in aliceDevice.acknowledged)
    }

    /**
     * Alice's update, as it first goes out, is answered a plain `404`, a peer the server knows nothing
     * of or anything on the way, which nothing earlier can have been stored behind: it is dropped,
     * nothing is reported, and that channel's renewal waits a day, while her channel to Carol is
     * renewed when due.
     */
    @Test
    fun `an update answered a plain 404 as it first goes out waits a day in its channel only`() =
        runBlocking<Unit> {
            val toCarol = channelWith(peerUuid = CAROL, secret = 3)

            aliceDevice.holdChannel(dueAt = now)
            aliceDevice.holdChannelTo(peerUuid = CAROL, mlsGroupId = toCarol, dueAt = now + 1.hours.inWholeMilliseconds)

            server.answersNotFoundTo = ALICE

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(1, server.triesFrom(ALICE))
            assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
            assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
            assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
            assertEquals(now + 1.days.inWholeMilliseconds, aliceDevice.channel().leafRenewalDueAt)
            assertEquals(now + 1.hours.inWholeMilliseconds, aliceDevice.channelTo(peerUuid = CAROL).leafRenewalDueAt)
            assertEquals(1.hours.inWholeSeconds, aliceDevice.booked.seconds.last())

            server.answersNotFoundTo = null
            now += 1.hours.inWholeMilliseconds

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(CAROL, server.commits().single().recipient)
            assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
            assertRenewedAt(aliceDevice.channelTo(peerUuid = CAROL), renewedAt = now)
        }

    /**
     * Alice built the channel and Bob has not been read in it: the Welcome still rides along, and her
     * leaf, due, waits. Once his first message is read, it goes in the same pass.
     */
    @Test
    fun `nothing is sent before the peer is seen`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now, pendingWelcome = creation.welcome)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertTrue(server.commits().isEmpty())
        assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))

        bobDevice.send(text = "joined")

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf("joined"), aliceDevice.offered)
        assertNull(aliceDevice.channel().pendingWelcome)
        assertEquals(ALICE, server.commits().single().sender)
        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
    }

    /**
     * Bob, back after a log-out, builds a new channel from Alice's last-resort key package, his
     * Welcome riding on his first message: her device joins it, and renews her leaf there in the
     * same pass, the key package's secret outliving the join.
     */
    @Test
    fun `a channel joined from a last-resort key package is renewed in the pass that joins it`() =
        runBlocking<Unit> {
            // The device records the join on its own clock.
            now = nowEpochMilliseconds() + 1.minutes.inWholeMilliseconds

            aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

            val rebuilt = rebuildForAlice(isLastResort = true)

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(listOf("rebuilt"), aliceDevice.offered)
            assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)
            assertContentEquals(channel, aliceDevice.channel().previousMlsGroupId)

            val update = server.commits().single()

            assertEquals(ALICE, update.sender)
            assertContentEquals(rebuilt, update.mlsGroupId)
            assertEquals(bob.rosterOf(mlsGroupId = rebuilt).epoch + 1, alice.rosterOf(mlsGroupId = rebuilt).epoch)
            assertRenewedAt(aliceDevice.channel(), renewedAt = now)

            // The channel it replaced is left as it was.
            assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        }

    /** The same from a one-time key package: Alice's leaf there is due a period on. */
    @Test
    fun `a channel joined from a one-time key package is renewed a period on`() = runBlocking<Unit> {
        now = nowEpochMilliseconds() + 1.minutes.inWholeMilliseconds

        aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        val rebuilt = rebuildForAlice(isLastResort = false)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf("rebuilt"), aliceDevice.offered)
        assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)
        assertTrue(server.commits().isEmpty())

        // A period on from the join, on the device's clock, a moment before the test's.
        val dueAt = assertNotNull(aliceDevice.channel().leafRenewalDueAt)

        val earliest = now + 6.days.inWholeMilliseconds - 2.minutes.inWholeMilliseconds

        assertTrue(dueAt in earliest..now + 8.days.inWholeMilliseconds, "$dueAt")
    }

    /**
     * Has Bob build a new channel with Alice from a key package of hers, her last-resort one when
     * [isLastResort], and send her a first message there with his Welcome, and returns its id.
     */
    private suspend fun rebuildForAlice(isLastResort: Boolean): ByteArray {
        val rebuilt = bob.createGroupWith(invitee = alice.inviteeKeyPackage(isLastResort = isLastResort))
        val hello = bob.encryptApplicationMessage(
            mlsGroupId = rebuilt.mlsGroupId,
            payload = "rebuilt".encodeToByteArray(),
        )

        server.deliver(BOB, ALICE, rebuilt.mlsGroupId, hello, welcome = rebuilt.welcome)

        return rebuilt.mlsGroupId
    }

    /**
     * Over what Alice may send everybody: her update is dropped, nothing having been stored, and due
     * again once the limit lifts, which the sync is booked for.
     */
    @Test
    fun `an update refused for the limit is made again once it lifts`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        server.rateLimited = ChannelCommitAnswer.RateLimited(retryAfterSeconds = 30, scope = MessageLimitScope.SENDER)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertTrue(server.commits().isEmpty())
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        assertEquals(now + 30.seconds.inWholeMilliseconds, aliceDevice.channel().leafRenewalDueAt)
        assertTrue(30L in aliceDevice.booked.seconds)

        server.rateLimited = null
        now += 31.seconds.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(ALICE, server.commits().single().sender)
        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
    }

    /**
     * A server that takes no Commit to a channel yet refuses Alice's update, due in her channels to
     * Bob and to Carol both: it is dropped, nothing is reported, and no update goes to anybody until a
     * day on, one sync booked for then. Her channel to Dave, held before renewals were kept track of
     * and not reached by the pass, is first due no sooner. Once the server takes them, those due go.
     */
    @Test
    fun `an update refused by a server taking no channel Commit has every channel wait a day`() = runBlocking<Unit> {
        val toCarol = channelWith(peerUuid = CAROL, secret = 3)
        val toDave = channelWith(peerUuid = DAVE, secret = 4)

        aliceDevice.holdChannel(dueAt = now)
        aliceDevice.holdChannelTo(peerUuid = CAROL, mlsGroupId = toCarol, dueAt = now)
        aliceDevice.holdChannelTo(peerUuid = DAVE, mlsGroupId = toDave, dueAt = null)

        assertEquals(listOf(BOB, CAROL, DAVE), aliceDevice.database.directChannelDao.getHeld().map { it.peerUuid })

        server.takesNoCommits = true

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf<ChannelCommitAnswer>(ChannelCommitAnswer.Closed), server.answersTo(ALICE))
        assertTrue(server.commits().isEmpty())
        assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
        assertFalse(alice.rosterOf(mlsGroupId = toCarol).hasPendingCommit)
        assertTrue(aliceDevice.database.directChannelDao.getPendingUpdates().isEmpty())

        val dayOn = now + 1.days.inWholeMilliseconds

        assertEquals(dayOn, aliceDevice.channel().leafRenewalDueAt)
        assertEquals(dayOn, aliceDevice.channelTo(peerUuid = CAROL).leafRenewalDueAt)

        val daveDueAt = assertNotNull(aliceDevice.channelTo(peerUuid = DAVE).leafRenewalDueAt)

        assertTrue(daveDueAt in dayOn..now + 7.days.inWholeMilliseconds, "$daveDueAt")
        assertEquals(listOf(1.days.inWholeSeconds), aliceDevice.booked.seconds)

        now += 1.hours.inWholeMilliseconds

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(1, server.answersTo(ALICE).size)

        server.takesNoCommits = false
        now = dayOn

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(
            setOfNotNull(BOB, CAROL, DAVE.takeIf { daveDueAt == dayOn }),
            server.commits().map { it.recipient }.toSet(),
        )
        assertEquals(firstEpoch + 1, alice.rosterOf(mlsGroupId = channel).epoch)
        assertFalse(alice.rosterOf(mlsGroupId = toCarol).hasPendingCommit)
        assertRenewedAt(aliceDevice.channelTo(peerUuid = CAROL), renewedAt = now)
    }

    /**
     * The server took no Commit to a channel as Alice's update first went out, its answer lost: sent
     * again, it is refused alike, which says the first was not stored either. It is dropped, every
     * channel waits a day, and what Bob sent meanwhile is read in the same pass.
     */
    @Test
    fun `an update a server taking no channel Commit refused unheard is dropped as it is sent again`() =
        runBlocking<Unit> {
            aliceDevice.holdChannel(dueAt = now)
            bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

            server.takesNoCommits = true
            server.losesAnswersTo = ALICE

            assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())
            assertTrue(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)

            bobDevice.send(text = "while Alice waits")

            server.losesAnswersTo = null

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(
                listOf<ChannelCommitAnswer>(ChannelCommitAnswer.Closed, ChannelCommitAnswer.Closed),
                server.answersTo(ALICE),
            )
            assertTrue(server.commits().isEmpty())
            assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
            assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
            assertNull(aliceDevice.database.directChannelDao.getPendingUpdate(peerUuid = BOB))
            assertEquals(now + 1.days.inWholeMilliseconds, aliceDevice.channel().leafRenewalDueAt)
            assertEquals(listOf("while Alice waits"), aliceDevice.offered)
            assertEquals(1.days.inWholeSeconds, aliceDevice.booked.seconds.last())
        }

    /**
     * Alice's updates to Bob and to Carol both went unanswered, the one to Bob lost on the way, the
     * one to Carol stored, before the server took no Commit to a channel, as one of its instances not
     * switched yet does. Sent again, the one to Bob first, it is refused as such and dropped, every
     * channel waiting a day; the one to Carol is still sent, answered as stored, and applied.
     */
    @Test
    fun `an update stored is still sent again after another is refused by a server taking no channel Commit`() =
        runBlocking<Unit> {
            val toCarol = channelWith(peerUuid = CAROL, secret = 3)
            val carolsFirstEpoch = alice.rosterOf(mlsGroupId = toCarol).epoch

            aliceDevice.holdChannel(dueAt = now)
            aliceDevice.holdChannelTo(peerUuid = CAROL, mlsGroupId = toCarol, dueAt = now)

            server.losesOnTheWayTo = BOB
            server.losesAnswersTo = ALICE

            assertIs<Result.Error<DirectMessageSyncError>>(aliceDevice.sync())

            assertEquals(CAROL, server.commits().single().recipient)
            assertEquals(
                listOf(BOB, CAROL),
                aliceDevice.database.directChannelDao.getPendingUpdates().map { it.peerUuid },
            )

            server.losesOnTheWayTo = null
            server.losesAnswersTo = null
            server.takesNoCommits = true

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(
                listOf(ChannelCommitAnswer.Stored, ChannelCommitAnswer.Closed, ChannelCommitAnswer.Stored),
                server.answersTo(ALICE),
            )
            assertEquals(1, server.commits().size)
            assertTrue(aliceDevice.database.directChannelDao.getPendingUpdates().isEmpty())

            assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
            assertFalse(alice.rosterOf(mlsGroupId = channel).hasPendingCommit)
            assertEquals(now + 1.days.inWholeMilliseconds, aliceDevice.channel().leafRenewalDueAt)

            assertFalse(alice.rosterOf(mlsGroupId = toCarol).hasPendingCommit)
            assertEquals(carolsFirstEpoch + 1, alice.rosterOf(mlsGroupId = toCarol).epoch)
            assertRenewedAt(aliceDevice.channelTo(peerUuid = CAROL), renewedAt = now)
        }

    /**
     * Has Alice build a channel with [peerUuid], whose secret is [secret] repeated, from a key package
     * of theirs, and them join it from the Welcome, pinning each other, and returns its id.
     */
    private suspend fun channelWith(peerUuid: String, secret: Byte): ByteArray {
        val peer = MlsClient(userUuid = peerUuid, secret = ByteArray(32) { secret }, store = InMemoryMlsStore())
        val created = alice.createGroupWith(invitee = peer.inviteeKeyPackage())

        peer.joinGroupFrom(welcome = created.welcome, peerUuid = ALICE, pinPeer = true)

        return created.mlsGroupId
    }

    /** A channel held before renewals were kept track of is given a moment within a period, and nothing goes yet. */
    @Test
    fun `a channel held before is given its first renewal within a period`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = null)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        val dueAt = assertNotNull(aliceDevice.channel().leafRenewalDueAt)

        assertTrue(dueAt in now..now + 7.days.inWholeMilliseconds, "$dueAt")
        assertTrue(server.commits().isEmpty())
    }

    /**
     * Alice's proposal to leave reaches Bob as a channel's message, and is refused, as before:
     * acknowledged, offered to nobody, and the channel left in its epoch, where what Alice sent
     * before it still reads.
     */
    @Test
    fun `a proposal in a channel is unreadable as before`() = runBlocking<Unit> {
        bobDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

        val before = alice.encryptApplicationMessage(mlsGroupId = channel, payload = "before".encodeToByteArray())
        val proposal = alice.loadGroup(mlsGroupId = channel).use { it.proposeSelfRemove() }

        assertEquals(ChannelMessageReading.Unreadable, bob.readChannelMessage(mlsGroupId = channel, message = proposal))

        val refused = server.deliver(ALICE, BOB, channel, proposal)
        server.deliver(ALICE, BOB, channel, before)

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        assertTrue(refused.uuid in bobDevice.acknowledged)
        assertEquals(listOf("before"), bobDevice.offered)
        assertEquals(firstEpoch, bob.rosterOf(mlsGroupId = channel).epoch)
        assertTrue(server.waitingFor(BOB).isEmpty())
    }

    /**
     * Alice, back after a log-out, resyncs her leaf from outside a group Bob reads as a channel: the
     * Commit is refused, as before, and Bob's device stays where it was.
     */
    @Test
    fun `a resync in a channel is unreadable as before`() = runBlocking<Unit> {
        val shared = alice.createGroup(
            groupUuid = GROUP,
            invitees = listOf(bob.inviteeKeyPackage()),
            welcomePayload = null,
        )
        val bobGroup = bob.joinGroup(
            welcome = shared.welcome,
            expectedGroupUuid = GROUP,
            expectedMembers = listOf(ALICE),
            pinMembers = false,
        ).mlsGroupId
        val exported = bob.rejoinGroupInfoIn(mlsGroupId = bobGroup)

        val aliceBack = MlsClient.restore(
            userUuid = ALICE,
            secret = ByteArray(32) { 9 },
            store = InMemoryMlsStore(),
            signaturePrivateKey = alice.signaturePrivateKey(),
            signaturePublicKey = alice.signaturePublicKey(),
        )
        aliceBack.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())

        val resync = aliceBack.rejoinGroupOf(
            groupInfo = exported.groupInfo,
            groupUuid = GROUP,
            expectedEpoch = exported.epoch,
            minEpoch = 0,
            expectedMembers = listOf(BOB),
            removedMembers = emptyList(),
            vouchedMembers = emptyMap(),
        ).commit

        assertTrue(isRejoinCommit(message = resync))
        assertEquals(ChannelMessageReading.Unreadable, bob.readChannelMessage(mlsGroupId = bobGroup, message = resync))

        val delivered = server.deliver(ALICE, BOB, bobGroup, resync)

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        assertTrue(delivered.uuid in bobDevice.acknowledged)
        assertTrue(bobDevice.offered.isEmpty())
        assertEquals(exported.epoch, bob.rosterOf(mlsGroupId = bobGroup).epoch)
    }

    /**
     * Alice pinned Mallory's key for Bob: his update in their channel is refused, a key-change alert
     * naming him, which fails no pass, and nothing he sends is read or acknowledged until she settles
     * it. His key is in the channel's tree, and shows the safety number his device does.
     */
    @Test
    fun `a peer's update refused for a pin is a key-change alert holding their messages`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)

        assertIs<Result.Success<Unit>>(bobDevice.sync())

        val update = server.commits().single()

        bobDevice.send(text = "after Bob's update")

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        val alert = assertNotNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))

        assertContentEquals(channel, alert.mlsGroupId)
        assertEquals(firstEpoch, alert.epoch)
        assertEquals(update.uuid, alert.messageUuid)
        assertContentEquals(mallory.signaturePublicKey(), alert.pinnedAtAlert)
        assertEquals(firstEpoch, alice.rosterOf(mlsGroupId = channel).epoch)
        assertTrue(update.uuid !in aliceDevice.acknowledged)
        assertEquals(2, server.waitingFor(ALICE).size)
        assertTrue(aliceDevice.offered.isEmpty())

        // Neither read nor renewed there, again.
        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(2, server.waitingFor(ALICE).size)
        assertEquals(1, server.commits().size)

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(BOB, found.memberUuid)
        assertEquals(bob.safetyNumberForKey(peerUserUuid = ALICE, peerSignatureKey = alice.signaturePublicKey()), found.safetyNumber)
    }

    /**
     * Alice found Bob's key genuine: it is pinned anew, and the channel kept, his update held there
     * read then with what he sent after it, and what he sends next.
     */
    @Test
    fun `a peer's key found genuine is pinned anew and what they sent is read in the channel kept`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        bobDevice.send(text = "after Bob's update")
        aliceDevice.sync()

        assertTrue(aliceDevice.offered.isEmpty())

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.confirm(peerUuid = BOB, safetyNumber = found.safetyNumber))

        assertContentEquals(bob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
        assertContentEquals(channel, aliceDevice.channel().mlsGroupId)
        assertFalse(aliceDevice.database.identityConflictDao.isBlocked(peerUuid = BOB))

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf("after Bob's update"), aliceDevice.offered)
        assertTrue(alice.rosterOf(mlsGroupId = channel).epoch > firstEpoch)

        bobDevice.sync()
        bobDevice.send(text = "after Alice's confirmation")

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(listOf("after Bob's update", "after Alice's confirmation"), aliceDevice.offered)
        assertTrue(server.waitingFor(ALICE).isEmpty())
    }

    /**
     * Alice confirmed Bob's key through their channel's alert: every group alert naming him goes
     * with it, for each group to read the Commit it refused again, and those naming anybody else stay.
     */
    @Test
    fun `a peer's key confirmed in the channel has every group alert naming them go`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        aliceDevice.sync()

        aliceDevice.recordGroupAlert(groupUuid = GROUP, memberUuid = BOB)
        aliceDevice.recordGroupAlert(groupUuid = OTHER_GROUP, memberUuid = BOB)
        aliceDevice.recordGroupAlert(groupUuid = THIRD_GROUP, memberUuid = CAROL)

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.confirm(peerUuid = BOB, safetyNumber = found.safetyNumber))

        assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
        assertEquals(listOf(THIRD_GROUP), aliceDevice.database.keyAlertDao.getGroupAlerts().map { it.groupUuid })
    }

    /**
     * Alice confirmed Bob's key through a group's alert, which pins it and has every other alert
     * naming him go, as `group.GroupKeyAlerts.confirm` does: the channel's among them, the update it
     * held is read, and what Bob sent after it.
     */
    @Test
    fun `a peer's key confirmed in a group has the channel's alert go and the update it held read`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            aliceDevice.holdChannel(dueAt = now)
            bobDevice.holdChannel(dueAt = now)
            bobDevice.sync()
            bobDevice.send(text = "after Bob's update")
            aliceDevice.sync()

            aliceDevice.recordGroupAlert(groupUuid = GROUP, memberUuid = BOB)
            aliceDevice.recordGroupAlert(groupUuid = OTHER_GROUP, memberUuid = BOB)

            alice.pinInstead(userUuid = BOB, signatureKey = bob.signaturePublicKey())
            aliceDevice.database.keyAlertDao.deleteOtherAlertsNaming(memberUuid = BOB, groupUuid = GROUP)

            assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
            assertEquals(listOf(GROUP), aliceDevice.database.keyAlertDao.getGroupAlerts().map { it.groupUuid })

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(listOf("after Bob's update"), aliceDevice.offered)
            assertTrue(alice.rosterOf(mlsGroupId = channel).epoch > firstEpoch)
            assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
        }

    /**
     * Alice's confirmation of Bob's key stopped once it was pinned, as a process that died there
     * leaves it: the alert is one she settles with no digits left to compare, and finishing it has
     * the channel read on.
     */
    @Test
    fun `a channel confirmation cut short after the key is pinned is finished without digits`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        bobDevice.send(text = "after Bob's update")
        aliceDevice.sync()

        alice.pinInstead(userUuid = BOB, signatureKey = bob.signaturePublicKey())

        assertEquals(KeyToVerify.Trusted(memberUuid = BOB), aliceDevice.keyToVerify())
        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.finish(peerUuid = BOB))
        assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertEquals(listOf("after Bob's update"), aliceDevice.offered)
    }

    /** A key the channel holds that this device pinned as the update was refused is nothing to verify, nor to finish. */
    @Test
    fun `a key the device pinned as the peer's update was refused is nothing to verify`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        aliceDevice.sync()

        val alert = assertNotNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))

        aliceDevice.database.keyAlertDao.deleteChannelAlert(peerUuid = BOB)
        aliceDevice.database.keyAlertDao.recordChannelAlert(
            ChannelKeyAlertEntity(
                peerUuid = BOB,
                mlsGroupId = alert.mlsGroupId,
                epoch = alert.epoch,
                messageUuid = alert.messageUuid,
                pinnedAtAlert = bob.signaturePublicKey(),
            ),
        )

        assertEquals(KeyToVerify.NothingToVerify, aliceDevice.keyToVerify())
        assertEquals(Result.Error(KeyAlertError.NothingToVerify), aliceDevice.keyAlerts.finish(peerUuid = BOB))
        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
    }

    /**
     * Nothing goes to Bob while his key in their channel waits to be verified, the key to Alice's
     * profile she owes him included: once she confirms his key, it goes out, and he reads it.
     */
    @Test
    fun `nothing is sent to a peer whose key waits to be verified until the user confirms it`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        aliceDevice.sync()

        val owed = "Alice's profile key".encodeToByteArray()

        assertEquals(
            Result.Error(DirectSendError.Channel(DirectChannelError.KeyChanged)),
            aliceDevice.sender.send(recipientUserUuid = BOB, payload = owed),
        )
        assertTrue(server.waitingFor(BOB).isEmpty())

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.confirm(peerUuid = BOB, safetyNumber = found.safetyNumber))
        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertIs<Result.Success<Unit>>(aliceDevice.sender.send(recipientUserUuid = BOB, payload = owed))

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertTrue("Alice's profile key" in bobDevice.offered)
    }

    /**
     * Alice removed Bob as a contact as her device read his update refused for her pin: the alert is
     * recorded once the channel's groups were dropped, naming one it no longer holds. It holds
     * nothing back: Bob's next channel is read, and what Alice owes him goes out there.
     */
    @Test
    fun `an alert naming a group the channel dropped holds nothing back`() = runBlocking<Unit> {
        now = nowEpochMilliseconds() + 1.minutes.inWholeMilliseconds

        aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)
        aliceDevice.database.directChannelDao.forgetRemoved(peerUuid = BOB)
        aliceDevice.database.keyAlertDao.recordChannelAlert(
            ChannelKeyAlertEntity(
                peerUuid = BOB,
                mlsGroupId = channel,
                epoch = firstEpoch,
                messageUuid = "update",
                pinnedAtAlert = mallory.signaturePublicKey(),
            ),
        )

        val rebuilt = rebuildForAlice(isLastResort = false)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(listOf("rebuilt"), aliceDevice.offered)
        assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)

        val owed = "Alice's profile key".encodeToByteArray()

        assertIs<Result.Success<Unit>>(aliceDevice.sender.send(recipientUserUuid = BOB, payload = owed))

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertEquals(listOf("Alice's profile key"), bobDevice.offered)
    }

    /**
     * Alice removed Bob as a contact as her device read his update refused for her pin, then added
     * him back, and he rebuilt their channel: the alert naming the group it dropped holds nothing
     * back, so it is neither shown, nor settled, nor announced. The alert his next update raises
     * there under her pin takes its place, and is.
     */
    @Test
    fun `an alert naming a group the channel dropped is neither shown nor announced`() = runBlocking<Unit> {
        now = nowEpochMilliseconds() + 1.minutes.inWholeMilliseconds

        aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)
        aliceDevice.database.directChannelDao.forgetRemoved(peerUuid = BOB)
        aliceDevice.database.keyAlertDao.recordChannelAlert(
            ChannelKeyAlertEntity(
                peerUuid = BOB,
                mlsGroupId = channel,
                epoch = firstEpoch,
                messageUuid = "update",
                pinnedAtAlert = mallory.signaturePublicKey(),
            ),
        )

        val rebuilt = rebuildForAlice(isLastResort = false)

        assertIs<Result.Success<Unit>>(aliceDevice.sync())
        assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)

        assertNull(aliceDevice.keyAlerts.observe(peerUuid = BOB).first())
        assertEquals(Result.Error(KeyAlertError.NoAlert), aliceDevice.keyAlerts.keyToVerify(peerUuid = BOB))
        assertEquals(Result.Error(KeyAlertError.NoAlert), aliceDevice.keyAlerts.finish(peerUuid = BOB))
        assertEquals(Result.Error(KeyAlertError.NoAlert), aliceDevice.keyAlerts.reject(peerUuid = BOB))
        assertFalse(aliceDevice.database.identityConflictDao.isBlocked(peerUuid = BOB))
        assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)
        assertTrue(aliceDevice.announcements.takeUnannounced().isEmpty())

        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())
        bobDevice.holdChannelTo(peerUuid = ALICE, mlsGroupId = rebuilt, dueAt = now)

        assertIs<Result.Success<Unit>>(bobDevice.sync())
        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertEquals(ChannelKeyAlert(peerUuid = BOB, peerName = null), aliceDevice.keyAlerts.observe(peerUuid = BOB).first())
        assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())
        assertEquals(listOf(BOB), aliceDevice.announcements.takeUnannounced().map { it.memberUuid })
    }

    /**
     * Alice removed Bob as a contact as her device read his update refused for her pin, and deleting
     * the channel's group failed: the alert names a group the channel no longer holds, which her
     * device still does. His update, read there again, is settled unread, nothing of it taken, the
     * group deleted with the alert, and nothing he sends is held back. Once Alice pins his own key,
     * his next channel is read, and nothing he sent in the group left.
     */
    @Test
    fun `a refused update in a group the channel dropped is settled unread and the group deleted`() =
        runBlocking<Unit> {
            now = nowEpochMilliseconds() + 1.minutes.inWholeMilliseconds

            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)
            bobDevice.holdChannel(dueAt = now)

            assertIs<Result.Success<Unit>>(bobDevice.sync())

            val update = server.commits().single()
            val after = bobDevice.send(text = "after Bob's update")

            aliceDevice.database.directChannelDao.forgetRemoved(peerUuid = BOB)
            aliceDevice.database.keyAlertDao.recordChannelAlert(
                ChannelKeyAlertEntity(
                    peerUuid = BOB,
                    mlsGroupId = channel,
                    epoch = firstEpoch,
                    messageUuid = update.uuid,
                    pinnedAtAlert = mallory.signaturePublicKey(),
                ),
            )

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertTrue(update.uuid in aliceDevice.acknowledged)
            assertTrue(after.uuid in aliceDevice.acknowledged)
            assertTrue(server.waitingFor(ALICE).isEmpty())
            assertFalse(alice.holdsGroup(mlsGroupId = channel))
            assertNull(aliceDevice.alertedGroup())
            assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
            assertTrue(aliceDevice.offered.isEmpty())

            alice.pinInstead(userUuid = BOB, signatureKey = bob.signaturePublicKey())

            val rebuilt = rebuildForAlice(isLastResort = false)

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(listOf("rebuilt"), aliceDevice.offered)
            assertContentEquals(rebuilt, aliceDevice.channel().mlsGroupId)
        }

    /**
     * Bob's update is refused for Alice's pin in the group of the request she sent him, which his
     * answer makes their channel: the alert holds what he sends from it on, the group kept, and it
     * shows once the channel holds that group.
     */
    @Test
    fun `a refused update in the group of a contact request is held until the channel holds it`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            aliceDevice.database.contactRequestDao.insertOutgoing(
                OutgoingContactRequestEntity(
                    mlsGroupId = channel,
                    recipientUserUuid = BOB,
                    handedProfileKeyHash = "hash",
                ),
            )
            bobDevice.holdChannel(dueAt = now)

            assertIs<Result.Success<Unit>>(bobDevice.sync())

            val update = server.commits().single()

            bobDevice.send(text = "after Bob's update")

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertTrue(update.uuid !in aliceDevice.acknowledged)
            assertEquals(2, server.waitingFor(ALICE).size)
            assertTrue(alice.holdsGroup(mlsGroupId = channel))
            assertContentEquals(channel, aliceDevice.alertedGroup())
            assertTrue(aliceDevice.offered.isEmpty())
            assertNull(aliceDevice.keyAlerts.observe(peerUuid = BOB).first())

            aliceDevice.holdChannel(dueAt = now + 3.days.inWholeMilliseconds)

            assertEquals(
                ChannelKeyAlert(peerUuid = BOB, peerName = null),
                aliceDevice.keyAlerts.observe(peerUuid = BOB).first(),
            )
            assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())
        }

    /**
     * The vault refuses the pin Alice's confirmation of Bob's key replaces there first: nothing
     * changed, her phone pinning Mallory's key still, and the alert holding his messages stays.
     */
    @Test
    fun `a peer's key whose backup could not be updated is not pinned`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        aliceDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        aliceDevice.vaultRefuses = true

        val refused = assertIs<Result.Error<KeyAlertError>>(
            aliceDevice.keyAlerts.confirm(peerUuid = BOB, safetyNumber = found.safetyNumber),
        )

        assertIs<KeyAlertError.Contacts>(refused.error)
        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
        assertEquals(found, aliceDevice.keyToVerify())
    }

    /** Alice found Bob's key not genuine: the pin stays, the channel goes, and Bob is blocked. */
    @Test
    fun `a peer's key found not genuine has the channel deleted and the peer blocked`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        aliceDevice.holdChannel(dueAt = now)
        bobDevice.holdChannel(dueAt = now)
        bobDevice.sync()
        aliceDevice.sync()

        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.reject(peerUuid = BOB))

        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNull(aliceDevice.database.keyAlertDao.getChannelAlert(peerUuid = BOB))
        assertNull(aliceDevice.channel().mlsGroupId)
        assertTrue(aliceDevice.database.identityConflictDao.isBlocked(peerUuid = BOB))
    }

    /**
     * Bob's key changed, his vault having lost the one it backed up, and his new phone invites Alice
     * into a new channel: her device, which pins his old key, refuses the invitation, records his key
     * as changed and holds what he sends, telling her of it once. The key a key package of his holds
     * shows the digits his phone does; confirmed, it is pinned, the invitation joined, and what he
     * sent read in the new channel.
     */
    @Test
    fun `a contact's invitation under another key is held as their key change and joined once confirmed`() =
        runBlocking<Unit> {
            aliceDevice.holdChannel(dueAt = null)

            val newBob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 8 }, store = InMemoryMlsStore())
            newBob.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

            val invitation = newBob.createGroupWith(invitee = alice.inviteeKeyPackage())
            val hello = newBob.encryptApplicationMessage(mlsGroupId = invitation.mlsGroupId, payload = "from Bob's new phone".encodeToByteArray())
            val stored = server.deliver(BOB, ALICE, invitation.mlsGroupId, hello, welcome = invitation.welcome)

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            val change = assertNotNull(aliceDevice.database.keyAlertDao.getContactKeyChange(peerUuid = BOB))

            assertNull(change.signatureKey)
            assertTrue(stored.uuid !in aliceDevice.acknowledged)
            assertTrue(aliceDevice.offered.isEmpty())
            assertEquals(listOf(BOB), aliceDevice.announcements.takeUnannounced().map { it.memberUuid })
            assertTrue(aliceDevice.announcements.takeUnannounced().isEmpty())
            assertNotNull(aliceDevice.keyAlerts.observe(peerUuid = BOB).first())

            // Held, pass after pass.
            assertIs<Result.Success<Unit>>(aliceDevice.sync())
            assertEquals(1, server.waitingFor(ALICE).size)

            aliceDevice.keyPackages[BOB] = Base64.Default.encode(newBob.inviteeKeyPackage().keyPackage)

            val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

            assertEquals(newBob.safetyNumberForKey(peerUserUuid = ALICE, peerSignatureKey = alice.signaturePublicKey()), found.safetyNumber)
            assertContentEquals(newBob.signaturePublicKey(), aliceDevice.database.keyAlertDao.getContactKeyChange(peerUuid = BOB)?.signatureKey)

            assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.confirm(peerUuid = BOB, safetyNumber = found.safetyNumber))

            assertContentEquals(newBob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
            assertNull(aliceDevice.database.keyAlertDao.getContactKeyChange(peerUuid = BOB))
            assertNull(aliceDevice.keyAlerts.observe(peerUuid = BOB).first())

            assertIs<Result.Success<Unit>>(aliceDevice.sync())

            assertEquals(listOf("from Bob's new phone"), aliceDevice.offered)
            assertContentEquals(invitation.mlsGroupId, aliceDevice.channel().mlsGroupId)
            assertTrue(server.waitingFor(ALICE).isEmpty())
        }

    /** Alice found Bob's new key not his: he is blocked, his invitation read no more, and the change goes. */
    @Test
    fun `a contact's changed key found not genuine has them blocked and nothing of theirs read`() = runBlocking<Unit> {
        aliceDevice.holdChannel(dueAt = null)

        val newBob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 8 }, store = InMemoryMlsStore())
        newBob.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

        val invitation = newBob.createGroupWith(invitee = alice.inviteeKeyPackage())
        val hello = newBob.encryptApplicationMessage(mlsGroupId = invitation.mlsGroupId, payload = "from Bob's new phone".encodeToByteArray())
        server.deliver(BOB, ALICE, invitation.mlsGroupId, hello, welcome = invitation.welcome)

        aliceDevice.sync()
        aliceDevice.keyPackages[BOB] = Base64.Default.encode(newBob.inviteeKeyPackage().keyPackage)
        assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.keyAlerts.reject(peerUuid = BOB))

        assertContentEquals(bob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNull(aliceDevice.database.keyAlertDao.getContactKeyChange(peerUuid = BOB))
        assertTrue(aliceDevice.database.identityConflictDao.isBlocked(peerUuid = BOB))

        assertIs<Result.Success<Unit>>(aliceDevice.sync())

        assertTrue(aliceDevice.offered.isEmpty())
        assertTrue(server.waitingFor(ALICE).isEmpty())
    }

    /** Asserts that the user's leaf in [channel] was renewed at [renewedAt]: due a period on, give or take. */
    private fun assertRenewedAt(channel: DirectChannelEntity, renewedAt: Long) {
        val dueAt = assertNotNull(channel.leafRenewalDueAt)

        assertTrue(dueAt in renewedAt + 6.days.inWholeMilliseconds..renewedAt + 8.days.inWholeMilliseconds, "$dueAt")
    }

    /** A message the server stored, as it was posted. */
    private class Stored(
        val uuid: String,
        val sender: String,
        val recipient: String,
        val mlsGroupId: ByteArray,
        val message: ByteArray,
    )

    /**
     * The server: one inbox per user, and one Commit per channel and epoch, read from the Commit's
     * cleartext header, as `POST /messages` keeps them.
     */
    private inner class Server {
        private var nextUuid = 0
        private val inboxes = mutableMapOf<String, MutableList<DirectMessageDto>>()
        private val stored = mutableListOf<Stored>()
        private val answers = mutableMapOf<String, MutableList<ChannelCommitAnswer>>()

        /** Run once, ahead of the next Commit from the user it is keyed by, before it is looked at. */
        val beforeNextCommitFrom = mutableMapOf<String, suspend () -> Unit>()

        /** The user whose Commits' answers are lost after the server acted on them, if any. */
        var losesAnswersTo: String? = null

        /** The user whose Commits something on the way answers a plain `404`, never forwarding them, if any. */
        var answersNotFoundTo: String? = null

        /** The recipient whose Commits are lost on the way, unanswered, never reaching the server, if any. */
        var losesOnTheWayTo: String? = null

        private val tries = mutableMapOf<String, Int>()

        /** The refusal every Commit gets, before anything is stored, while set. */
        var rateLimited: ChannelCommitAnswer.RateLimited? = null

        /**
         * Whether the server takes no Commit to a channel, see [ChannelCommitAnswer.Closed]: a resend
         * of one it stored is still answered as stored, and one for an epoch another took as taken.
         */
        var takesNoCommits = false

        /** Every channel Commit stored, in order. */
        fun commits(): List<Stored> = stored.filter { isChannelCommit(it.message) }

        /** What the server answered every Commit from [sender], lost or not. */
        fun answersTo(sender: String): List<ChannelCommitAnswer> = answers[sender].orEmpty()

        /** How many Commits [sender] posted, whether the server saw them or not. */
        fun triesFrom(sender: String): Int = tries[sender] ?: 0

        fun waitingFor(userUuid: String): List<DirectMessageDto> = inboxes[userUuid].orEmpty().toList()

        fun acknowledge(userUuid: String, messageUuids: List<String>) {
            inboxes[userUuid]?.removeAll { it.uuid in messageUuids }
        }

        /** `POST /messages` from [sender]. */
        suspend fun post(sender: String, body: SendDirectMessageBody): ChannelCommitAnswer {
            val envelope = assertNotNull(DirectMessageEnvelope.parse(ciphertext = body.ciphertext))

            if (!isChannelCommit(envelope.message)) {
                deliver(sender, body.recipientUserUuid, envelope.mlsGroupId, envelope.message)

                return ChannelCommitAnswer.Stored
            }

            tries[sender] = triesFrom(sender) + 1

            if (sender == answersNotFoundTo) return ChannelCommitAnswer.Refused(NetworkError.NOT_FOUND)

            if (body.recipientUserUuid == losesOnTheWayTo) {
                return ChannelCommitAnswer.Failed(NetworkError.REQUEST_TIMEOUT)
            }

            beforeNextCommitFrom.remove(sender)?.invoke()

            val answer = commit(sender = sender, recipient = body.recipientUserUuid, envelope = envelope)

            answers.getOrPut(sender) { mutableListOf() } += answer

            return if (sender == losesAnswersTo) ChannelCommitAnswer.Failed(NetworkError.REQUEST_TIMEOUT) else answer
        }

        /**
         * Stores [message] for [recipient] as [sender]'s, in [mlsGroupId], with [welcome] riding
         * along, as any message is.
         */
        fun deliver(
            sender: String,
            recipient: String,
            mlsGroupId: ByteArray,
            message: ByteArray,
            welcome: ByteArray? = null,
        ): Stored {
            val uuid = "m${nextUuid++}"

            inboxes.getOrPut(recipient) { mutableListOf() } += DirectMessageDto(
                uuid = uuid,
                senderUserUuid = sender,
                ciphertext = DirectMessageEnvelope(mlsGroupId = mlsGroupId, message = message, welcome = welcome)
                    .serialize(),
                createdAt = "2027-01-15T08:00:00.000Z",
            )

            return Stored(uuid = uuid, sender = sender, recipient = recipient, mlsGroupId = mlsGroupId, message = message)
                .also { stored += it }
        }

        private fun commit(sender: String, recipient: String, envelope: DirectMessageEnvelope): ChannelCommitAnswer {
            rateLimited?.let { return it }

            val epoch = checkNotNull(commitEpochOf(envelope.message))
            val claimed = stored.filter {
                isChannelCommit(it.message) && it.mlsGroupId.contentEquals(envelope.mlsGroupId)
            }

            claimed.firstOrNull { commitEpochOf(it.message) == epoch }?.let { recorded ->
                val isResend = recorded.sender == sender && recorded.message.contentEquals(envelope.message)

                return if (isResend) ChannelCommitAnswer.Stored else ChannelCommitAnswer.Taken
            }

            if (claimed.any { checkNotNull(commitEpochOf(it.message)) > epoch }) return ChannelCommitAnswer.Taken

            if (takesNoCommits) return ChannelCommitAnswer.Closed

            deliver(sender, recipient, envelope.mlsGroupId, envelope.message)

            return ChannelCommitAnswer.Stored
        }
    }

    /** One user's device: their MLS client, an in-memory database, and the sync of their direct messages. */
    private inner class Device(val client: MlsClient, val peerUuid: String) {
        val userUuid = client.userUuid()

        val database: AppDatabase = Room.inMemoryDatabaseBuilder<AppDatabase>()
            .setDriver(NativeSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()
            .also { databases += it }

        val acknowledged = mutableListOf<String>()
        val offered = mutableListOf<String>()
        val booked = ResendsBooked()

        private val httpClient = DuckCountClient(
            sessionExpiry = SessionExpiry(),
            localDataDao = database.localDataDao,
            sessionLeftovers = emptyList(),
            updateRequirement = UpdateRequirement(),
        )

        /** What records the channel and what is read in it, as on a device. Nothing here builds one. */
        private val channels = DirectChannelRepository(
            directChannelDao = database.directChannelDao,
            contactDao = database.contactDao,
            identityConflictDao = database.identityConflictDao,
            keyPackageApi = KeyPackageApi(client = httpClient),
            mlsIdentityRepository = MlsIdentityRepository(
                mlsStore = InMemoryMlsStore(),
                vaultRepository = VaultRepository(vaultApi = VaultApi(client = httpClient)),
                identityConflictDao = database.identityConflictDao,
                wakeList = WakeList(
                    contactDao = database.contactDao,
                    contactRequestDao = database.contactRequestDao,
                    groupMemberDao = database.groupMemberDao,
                    blockedUserDao = database.blockedUserDao,
                    store = null,
                ),
                pinCopyStore = InMemoryPinCopyStore(),
            ),
        )

        private val renewal = ChannelLeafRenewal(
            directChannelDao = database.directChannelDao,
            client = { Result.Success(client) },
            isBlocked = { false },
            sendUpdate = { recipientUserUuid, mlsGroupId, commit ->
                server.post(
                    sender = userUuid,
                    body = SendDirectMessageBody(
                        recipientUserUuid = recipientUserUuid,
                        ciphertext = DirectMessageEnvelope(mlsGroupId = mlsGroupId, message = commit).serialize(),
                    ),
                )
            },
            resendScheduler = booked,
            now = { now },
        )

        private val handler = object : DirectMessageHandler {
            override suspend fun handle(
                senderUserUuid: String,
                mlsGroupId: ByteArray,
                payload: ByteArray,
            ): DirectMessageHandling {
                offered += payload.decodeToString()

                return DirectMessageHandling.HANDLED
            }
        }

        private val directMessageSync = DirectMessageSync(
            restoreContacts = { Result.Success(Unit) },
            listMessages = { Result.Success(ListDirectMessagesResponse(messages = server.waitingFor(userUuid))) },
            acknowledge = { body ->
                acknowledged += body.messageUuids
                server.acknowledge(userUuid = userUuid, messageUuids = body.messageUuids)
                Result.Success(Unit)
            },
            client = { Result.Success(client) },
            isBlocked = database.identityConflictDao::isBlocked,
            isGroup = { false },
            completeAcceptanceIn = { _, _, _ -> Result.Success(Unit) },
            isKnownPeer = { true },
            adopt = channels::adopt,
            noteReadIn = channels::noteReadIn,
            claimReply = { _, _ -> false },
            replyIn = { _, _, _ -> },
            handlers = listOf(handler),
            resendUpdates = renewal::resendPending,
            renewLeaves = renewal::renewDue,
            alertedPeers = database.keyAlertDao::getAlertedPeerUuids,
            recordKeyAlert = database.keyAlertDao::recordChannelAlert,
            keepAlertGroup = channels::keepAlertGroup,
            isContact = { true },
            recordContactKeyChange = { peerUuid ->
                database.keyAlertDao.recordContactKeyChange(peerUuid = peerUuid, signatureKey = null, isAnnounced = false)
            },
        )

        /** The key package the server hands out next for each user, Base64, as it does. */
        val keyPackages = mutableMapOf<String, String>()

        /** Whether the vault refuses the pin a key-change alert's settling replaces there. */
        var vaultRefuses = false

        /** What sends the peer a message, as any direct message goes, in the channel stored. */
        val sender = DirectMessageSender(
            ensureChannel = { peerUuid ->
                database.directChannelDao.get(peerUuid = peerUuid)?.mlsGroupId
                    ?.let { Result.Success(DirectChannel(mlsGroupId = it, welcome = null)) }
                    ?: Result.Error(DirectChannelError.Unreachable)
            },
            noteWelcomeAttached = {},
            hasKeyAlert = database.keyAlertDao::hasChannelAlert,
            encrypt = { mlsGroupId, payload ->
                Result.Success(client.encryptApplicationMessage(mlsGroupId = mlsGroupId, payload = payload))
            },
            post = { body ->
                server.post(sender = userUuid, body = body)

                Result.Success(Unit)
            },
            postCommit = { error("Not used here") },
            listWaiting = { error("Not used here") },
            receiveAccountDeletion = {},
        )

        val keyAlerts = ChannelKeyAlerts(
            alert = database.keyAlertDao::getChannelAlert,
            alertAsFlow = database.keyAlertDao::getChannelAlertAsFlow,
            deleteAlerts = database.keyAlertDao::deleteAlertsNaming,
            displayName = { flowOf(null) },
            verifiedSafetyNumber = { null },
            client = { Result.Success(client) },
            repin = { userUuid, signatureKey ->
                val cleared = client.pinnedSignatureKey(userUuid = userUuid)

                client.pinInstead(userUuid = userUuid, signatureKey = signatureKey)

                Result.Success(cleared)
            },
            repinInVault = { _, _, _ ->
                if (vaultRefuses) Result.Error(ContactSyncError.Vault(VaultError.Network(NetworkError.UNREACHABLE))) else Result.Success(Unit)
            },
            forget = channels::forget,
            block = { database.identityConflictDao.insert(IdentityConflictEntity(peerUuid = it)) },
            contactKeyChange = database.keyAlertDao::getContactKeyChange,
            contactKeyChangeAsFlow = database.keyAlertDao::getContactKeyChangeAsFlow,
            keepContactKey = database.keyAlertDao::setContactKeyChangeKey,
            deleteContactKeyChange = database.keyAlertDao::deleteContactKeyChange,
            consumeKeyPackage = { peerUuid ->
                keyPackages[peerUuid]?.let { Result.Success(it) } ?: Result.Error(NetworkError.NOT_FOUND)
            },
        )

        val announcements = KeyChangeAnnouncements(
            keyAlertDao = database.keyAlertDao,
            groupDao = database.groupDao,
            userDao = database.userDao,
        )

        suspend fun sync() = directMessageSync.sync()

        /** Records a key-change alert in the group [groupUuid] naming [memberUuid], as the group sync does. */
        suspend fun recordGroupAlert(groupUuid: String, memberUuid: String) {
            database.keyAlertDao.recordGroupAlert(
                GroupKeyAlertEntity(
                    groupUuid = groupUuid,
                    memberUuid = memberUuid,
                    epoch = 1,
                    messageUuid = "$groupUuid-commit",
                    pinnedAtAlert = mallory.signaturePublicKey(),
                ),
            )
        }

        suspend fun keyToVerify(): KeyToVerify =
            assertIs<Result.Success<KeyToVerify>>(keyAlerts.keyToVerify(peerUuid = peerUuid)).data

        /** The group the alert of the channel to the peer names, whether or not the channel holds it. */
        suspend fun alertedGroup(): ByteArray? =
            database.useReaderConnection { connection ->
                connection.usePrepared("SELECT mlsGroupId FROM ChannelKeyAlertEntity WHERE peerUuid = ?") { statement ->
                    statement.bindText(1, peerUuid)

                    if (statement.step()) statement.getBlob(0) else null
                }
            }

        /** Records the channel to [peerUuid] in the shared group, due at [dueAt]. */
        suspend fun holdChannel(dueAt: Long?, pendingWelcome: ByteArray? = null) {
            holdChannelTo(peerUuid = peerUuid, mlsGroupId = channel, dueAt = dueAt, pendingWelcome = pendingWelcome)
        }

        /** Records the channel to [peerUuid] in [mlsGroupId], due at [dueAt]. */
        suspend fun holdChannelTo(
            peerUuid: String,
            mlsGroupId: ByteArray,
            dueAt: Long?,
            pendingWelcome: ByteArray? = null,
        ) {
            database.directChannelDao.upsert(
                DirectChannelEntity(
                    peerUuid = peerUuid,
                    mlsGroupId = mlsGroupId,
                    previousMlsGroupId = null,
                    olderMlsGroupId = null,
                    pendingWelcome = pendingWelcome,
                    pendingWelcomeSince = pendingWelcome?.let { now },
                    replyBudgetFullAt = null,
                    leafRenewalDueAt = dueAt,
                ),
            )
        }

        suspend fun dueAt(dueAt: Long) {
            database.directChannelDao.setLeafRenewalDueAt(peerUuid = peerUuid, mlsGroupId = channel, dueAt = dueAt)
        }

        suspend fun channel(): DirectChannelEntity = channelTo(peerUuid = peerUuid)

        suspend fun channelTo(peerUuid: String): DirectChannelEntity =
            assertNotNull(database.directChannelDao.get(peerUuid = peerUuid))

        /** Sends [text] to the peer in the channel, as any direct message goes. */
        suspend fun send(text: String): Stored {
            val message = client.encryptApplicationMessage(mlsGroupId = channel, payload = text.encodeToByteArray())

            return server.deliver(userUuid, peerUuid, channel, message)
        }
    }
}

/** Has this client pin [signatureKey] for [userUuid] in place of whatever it pinned for them. */
private fun MlsClient.pinInstead(userUuid: String, signatureKey: ByteArray) {
    clearIdentityPin(userUuid = userUuid)
    pinIdentity(userUuid = userUuid, signatureKey = signatureKey)
}

/** Whether [message] is a Commit the server keeps one of for each channel and epoch: a member's, never a resync. */
private fun isChannelCommit(message: ByteArray): Boolean = commitEpochOf(message) != null && !isRejoinCommit(message)
