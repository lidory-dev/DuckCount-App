package database.data.local.dao

import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.PendingChannelUpdateEntity
import database.withInMemoryDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOB = "22222222-2222-2222-2222-222222222222"

private val CHANNEL = byteArrayOf(1, 1)
private val NEXT_CHANNEL = byteArrayOf(2, 2)

/**
 * What the renewal of the user's leaf in a channel keeps of it, see `channel.ChannelLeafRenewal`, run
 * on the database itself: each stamp is of the group it was made in, and left alone once the channel
 * moved on to another.
 */
class DirectChannelDaoTest {

    /** The peer is read at an epoch, then a later one, then, late, an earlier one, which says nothing new. */
    @Test
    fun `the peer's epoch only moves forward`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.directChannelDao

            dao.upsert(channel(mlsGroupId = CHANNEL))

            dao.notePeerEpoch(peerUuid = BOB, mlsGroupId = CHANNEL, epoch = 3)
            dao.notePeerEpoch(peerUuid = BOB, mlsGroupId = CHANNEL, epoch = 5)
            dao.notePeerEpoch(peerUuid = BOB, mlsGroupId = CHANNEL, epoch = 4)

            assertEquals(5L, dao.get(peerUuid = BOB)?.peerEpoch)
        }
    }

    /**
     * An update built in the group the channel moved on from: applied, it stamps nothing on the group
     * the channel holds now, whose leaf is its own.
     */
    @Test
    fun `an update applied in a group the channel moved on from stamps nothing`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.directChannelDao
            val update = PendingChannelUpdateEntity(
                peerUuid = BOB,
                mlsGroupId = CHANNEL,
                commitMessage = byteArrayOf(9),
                commitEpoch = 2,
            )

            dao.upsert(channel(mlsGroupId = CHANNEL))
            dao.insertPendingUpdate(update = update)
            dao.upsert(channel(mlsGroupId = NEXT_CHANNEL, leafRenewalDueAt = 7))

            dao.notePeerEpoch(peerUuid = BOB, mlsGroupId = CHANNEL, epoch = 3)
            dao.setLeafRenewalDueAt(peerUuid = BOB, mlsGroupId = CHANNEL, dueAt = 11)
            dao.takeAppliedUpdate(update = assertNotNull(dao.getPendingUpdate(peerUuid = BOB)), dueAt = 13)

            val held = assertNotNull(dao.get(peerUuid = BOB))

            assertEquals(7L, held.leafRenewalDueAt)
            assertNull(held.peerEpoch)
            assertTrue(dao.getPendingUpdates().isEmpty())
        }
    }

    /** Refused, an update is dropped and its channel due again when said, or when it was due. */
    @Test
    fun `an update refused is dropped and its channel due again`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.directChannelDao
            val update = PendingChannelUpdateEntity(
                peerUuid = BOB,
                mlsGroupId = CHANNEL,
                commitMessage = byteArrayOf(9),
                commitEpoch = 2,
            )

            dao.upsert(channel(mlsGroupId = CHANNEL, leafRenewalDueAt = 5))
            dao.insertPendingUpdate(update = update)
            dao.dropUpdate(update = update, dueAt = null)

            assertEquals(5L, dao.get(peerUuid = BOB)?.leafRenewalDueAt)
            assertNull(dao.getPendingUpdate(peerUuid = BOB))

            dao.insertPendingUpdate(update = update)
            dao.dropUpdate(update = update, dueAt = 17)

            assertEquals(17L, dao.get(peerUuid = BOB)?.leafRenewalDueAt)
            assertNull(dao.getPendingUpdate(peerUuid = BOB))
        }
    }

    /** Removed as a contact, the peer's channel holds no group, and nothing of its renewal. */
    @Test
    fun `a channel cleared keeps nothing of its renewal`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.directChannelDao

            dao.upsert(channel(mlsGroupId = CHANNEL, leafRenewalDueAt = 5))
            dao.notePeerEpoch(peerUuid = BOB, mlsGroupId = CHANNEL, epoch = 3)
            dao.clear(peerUuid = BOB)

            val cleared = assertNotNull(dao.get(peerUuid = BOB))

            assertNull(cleared.leafRenewalDueAt)
            assertNull(cleared.peerEpoch)
            assertTrue(dao.getHeld().isEmpty())
        }
    }

    private fun channel(mlsGroupId: ByteArray, leafRenewalDueAt: Long? = null) = DirectChannelEntity(
        peerUuid = BOB,
        mlsGroupId = mlsGroupId,
        previousMlsGroupId = null,
        olderMlsGroupId = null,
        pendingWelcome = null,
        pendingWelcomeSince = null,
        replyBudgetFullAt = null,
        leafRenewalDueAt = leafRenewalDueAt,
    )
}
