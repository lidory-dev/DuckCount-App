package database.data.local.dao

import database.data.local.entity.ChannelKeyAlertEntity
import database.data.local.entity.DirectChannelEntity
import database.withInMemoryDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"

private val CURRENT = byteArrayOf(1, 1)
private val PREVIOUS = byteArrayOf(2, 2)
private val OLDER = byteArrayOf(3, 3)
private val DROPPED = byteArrayOf(4, 4)
private val DROPPED_BEFORE = byteArrayOf(5, 5)

/**
 * Which key-change alerts of channels hold anything back, see [KeyAlertDao.hasChannelAlert], run on
 * the database itself: those naming a group their channel holds.
 */
class KeyAlertDaoTest {

    /** An alert counts while it names any of the three groups its channel keeps, and no other. */
    @Test
    fun `a channel alert counts only while its channel holds its group`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.keyAlertDao

            database.directChannelDao.upsert(channel(mlsGroupId = CURRENT, previous = PREVIOUS, older = OLDER))

            for (held in listOf(CURRENT, PREVIOUS, OLDER)) {
                dao.deleteChannelAlert(peerUuid = BOB)
                assertTrue(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = held)))

                assertTrue(dao.hasChannelAlert(peerUuid = BOB))
                assertEquals(listOf(BOB), dao.getAlertedPeerUuids())
            }

            dao.deleteChannelAlert(peerUuid = BOB)
            dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = DROPPED))
            dao.recordChannelAlert(alert(peerUuid = CAROL, mlsGroupId = CURRENT))

            assertFalse(dao.hasChannelAlert(peerUuid = BOB))
            assertFalse(dao.hasChannelAlert(peerUuid = CAROL))
            assertTrue(dao.getAlertedPeerUuids().isEmpty())

            dao.deleteChannelAlert(peerUuid = BOB)
            dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT))
            database.directChannelDao.clear(peerUuid = BOB)

            assertFalse(dao.hasChannelAlert(peerUuid = BOB))
            assertTrue(dao.getAlertedPeerUuids().isEmpty())
        }
    }

    /**
     * An alert recorded once its channel had dropped its group, as the peer was removed, gives way to
     * one raised in a group the channel holds, and to no other; one naming a group it holds stays.
     */
    @Test
    fun `an alert naming a group the channel dropped gives way to one in a group it holds`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.keyAlertDao

            database.directChannelDao.upsert(channel(mlsGroupId = CURRENT))

            assertTrue(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = DROPPED_BEFORE)))
            assertFalse(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = DROPPED)))
            assertContentEquals(DROPPED_BEFORE, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).mlsGroupId)

            assertTrue(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT, epoch = 7)))
            assertContentEquals(CURRENT, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).mlsGroupId)
            assertTrue(dao.hasChannelAlert(peerUuid = BOB))

            assertFalse(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT, epoch = 8)))
            assertEquals(7L, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).epoch)
        }
    }

    private fun channel(mlsGroupId: ByteArray?, previous: ByteArray? = null, older: ByteArray? = null) =
        DirectChannelEntity(
            peerUuid = BOB,
            mlsGroupId = mlsGroupId,
            previousMlsGroupId = previous,
            olderMlsGroupId = older,
            pendingWelcome = null,
            pendingWelcomeSince = null,
            replyBudgetFullAt = null,
            leafRenewalDueAt = null,
        )

    private fun alert(peerUuid: String, mlsGroupId: ByteArray, epoch: Long = 3) = ChannelKeyAlertEntity(
        peerUuid = peerUuid,
        mlsGroupId = mlsGroupId,
        epoch = epoch,
        messageUuid = "m$epoch",
        pinnedAtAlert = null,
    )
}
