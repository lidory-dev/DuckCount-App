package database.data.local.dao

import androidx.room.useReaderConnection
import database.AppDatabase
import database.data.local.entity.ChannelKeyAlertEntity
import database.data.local.entity.DirectChannelEntity
import database.withInMemoryDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"

private val CURRENT = byteArrayOf(1, 1)
private val PREVIOUS = byteArrayOf(2, 2)
private val OLDER = byteArrayOf(3, 3)
private val DROPPED = byteArrayOf(4, 4)
private val DROPPED_BEFORE = byteArrayOf(5, 5)

/** Signature keys a contact's key packages held, the older and the newer. */
private val OLD_KEY = ByteArray(32) { 1 }
private val NEW_KEY = ByteArray(32) { 2 }

/**
 * Which key-change alerts of channels hold anything back, see [KeyAlertDao.hasChannelAlert], and are
 * shown or announced, run on the database itself: those naming a group their channel holds. And
 * what a contact's key changed outside any channel keeps, see [KeyAlertDao.recordContactKeyChange].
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
            assertContentEquals(DROPPED_BEFORE, recordedGroupOf(database, peerUuid = BOB))

            assertTrue(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT, epoch = 7)))
            assertContentEquals(CURRENT, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).mlsGroupId)
            assertTrue(dao.hasChannelAlert(peerUuid = BOB))

            assertFalse(dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT, epoch = 8)))
            assertEquals(7L, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).epoch)
        }
    }

    /** An alert is shown and announced only while it names one of the groups its channel keeps. */
    @Test
    fun `a channel alert is read only while its channel holds its group`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.keyAlertDao

            database.directChannelDao.upsert(channel(mlsGroupId = CURRENT, previous = PREVIOUS, older = OLDER))

            for (held in listOf(CURRENT, PREVIOUS, OLDER)) {
                dao.deleteChannelAlert(peerUuid = BOB)
                dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = held))

                assertContentEquals(held, assertNotNull(dao.getChannelAlert(peerUuid = BOB)).mlsGroupId)
                assertContentEquals(held, assertNotNull(dao.getChannelAlertAsFlow(peerUuid = BOB).first()).mlsGroupId)
                assertEquals(listOf(BOB), dao.getUnannouncedChannelAlerts().map { it.peerUuid })
            }

            dao.deleteChannelAlert(peerUuid = BOB)
            dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = DROPPED))
            dao.recordChannelAlert(alert(peerUuid = CAROL, mlsGroupId = CURRENT))

            for (peerUuid in listOf(BOB, CAROL)) {
                assertNull(dao.getChannelAlert(peerUuid = peerUuid))
                assertNull(dao.getChannelAlertAsFlow(peerUuid = peerUuid).first())
            }
            assertTrue(dao.getUnannouncedChannelAlerts().isEmpty())

            dao.deleteChannelAlert(peerUuid = BOB)
            dao.recordChannelAlert(alert(peerUuid = BOB, mlsGroupId = CURRENT))
            database.directChannelDao.clear(peerUuid = BOB)

            assertNull(dao.getChannelAlert(peerUuid = BOB))
            assertNull(dao.getChannelAlertAsFlow(peerUuid = BOB).first())
            assertTrue(dao.getUnannouncedChannelAlerts().isEmpty())
        }
    }

    /**
     * A contact's key changed outside any channel: recorded once, the newest key a key package held
     * replacing the one kept, none read leaving it, their messages held, and told of once.
     */
    @Test
    fun `a contact's key change keeps the newest key read and holds what they send`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.keyAlertDao

            assertTrue(dao.recordContactKeyChange(peerUuid = BOB, signatureKey = null, isAnnounced = false))
            assertNull(assertNotNull(dao.getContactKeyChange(peerUuid = BOB)).signatureKey)
            assertEquals(listOf(BOB), dao.getAlertedPeerUuids())

            assertFalse(dao.recordContactKeyChange(peerUuid = BOB, signatureKey = OLD_KEY, isAnnounced = false))
            assertContentEquals(OLD_KEY, dao.getContactKeyChange(peerUuid = BOB)?.signatureKey)

            dao.recordContactKeyChange(peerUuid = BOB, signatureKey = null, isAnnounced = false)
            assertContentEquals(OLD_KEY, dao.getContactKeyChange(peerUuid = BOB)?.signatureKey)

            dao.recordContactKeyChange(peerUuid = BOB, signatureKey = NEW_KEY, isAnnounced = false)
            assertContentEquals(NEW_KEY, dao.getContactKeyChangeAsFlow(peerUuid = BOB).first()?.signatureKey)

            assertEquals(listOf(BOB), dao.getUnannouncedContactKeyChanges().map { it.peerUuid })
            dao.markContactKeyChangeAnnounced(peerUuid = BOB)
            assertTrue(dao.getUnannouncedContactKeyChanges().isEmpty())

            // The user was looking at it: nothing to tell.
            dao.recordContactKeyChange(peerUuid = CAROL, signatureKey = NEW_KEY, isAnnounced = true)
            assertTrue(dao.getUnannouncedContactKeyChanges().isEmpty())
        }
    }

    /** Settled by the user pinning the contact's key, through it or another alert naming them. */
    @Test
    fun `a contact's key change goes with every alert naming them`() = runBlocking<Unit> {
        withInMemoryDatabase { database ->
            val dao = database.keyAlertDao

            dao.recordContactKeyChange(peerUuid = BOB, signatureKey = NEW_KEY, isAnnounced = false)
            dao.deleteAlertsNaming(peerUuid = BOB)

            assertNull(dao.getContactKeyChange(peerUuid = BOB))
            assertTrue(dao.getAlertedPeerUuids().isEmpty())

            dao.recordContactKeyChange(peerUuid = BOB, signatureKey = NEW_KEY, isAnnounced = false)
            dao.deleteOtherAlertsNaming(memberUuid = BOB, groupUuid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")

            assertNull(dao.getContactKeyChange(peerUuid = BOB))
        }
    }

    /** The group the alert recorded for the channel to [peerUuid] names, whether or not the channel holds it. */
    private suspend fun recordedGroupOf(database: AppDatabase, peerUuid: String): ByteArray? =
        database.useReaderConnection { connection ->
            connection.usePrepared("SELECT mlsGroupId FROM ChannelKeyAlertEntity WHERE peerUuid = ?") { statement ->
                statement.bindText(1, peerUuid)

                if (statement.step()) statement.getBlob(0) else null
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
