package database

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.NativeSQLiteDriver
import androidx.sqlite.execSQL
import database.data.local.entity.ContactRequestEntity
import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.GroupEntity
import database.data.local.entity.GroupKeyAlertEntity
import database.data.local.entity.GroupKeyEntity
import database.data.local.entity.MembershipChangeKind
import database.data.local.entity.PendingChannelUpdateEntity
import database.data.local.entity.PendingMembershipChangeEntity
import database.domain.CurrencyCatalog
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"

private const val REQUEST = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

private const val GROUP = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

/** The identity of version 1, as `shared/schemas/database.AppDatabase/1.json` records what v1.0.0 shipped. */
private const val VERSION_1_IDENTITY_HASH = "e52733787107070a4fbba3ba59f1d956"

/** The identity of version 3, as `shared/schemas/database.AppDatabase/3.json` records it. */
private const val VERSION_3_IDENTITY_HASH = "d7d7e8cf0eb6f698e62fee2283fed3c0"

/** The identity of version 4, as `shared/schemas/database.AppDatabase/4.json` records it. */
private const val VERSION_4_IDENTITY_HASH = "fb21c691c9a68e31a1cf7ec2ea4e04f7"

/** The identity of version 5, as `shared/schemas/database.AppDatabase/5.json` records it. */
private const val VERSION_5_IDENTITY_HASH = "188efd4028011193d6fd2475c596e0ac"

/** What version 5 adds to tables that were there before it, as `ALTER TABLE` takes it off again. */
private val VERSION_5_COLUMNS = listOf(
    "DirectChannelEntity DROP COLUMN leafRenewalDueAt",
    "DirectChannelEntity DROP COLUMN peerEpoch",
    "ContactRequestEntity DROP COLUMN isFromLastResort",
)

/** What version 6 adds to tables that were there before it, as `ALTER TABLE` takes it off again. */
private val VERSION_6_COLUMNS = listOf(
    "GroupKeyEntity DROP COLUMN commitMessageUuid",
    "GroupKeyEntity DROP COLUMN isOwnCommit",
)

/**
 * What a database a released build wrote comes to once a later one opens it, see the versions in
 * [AppDatabase]: Room runs the migrations, then checks every table against what this build expects,
 * and an install whose migration is missing or wrong would end the app as it opens.
 *
 * On a file, as an install's is, and on the system's SQLite, as [withInMemoryDatabase] is: what is
 * migrated is the schema, which SQLCipher leaves as it is.
 */
class DatabaseMigrationTest {

    private val path = NSTemporaryDirectory() + "migration-${NSUUID().UUIDString}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun deleteFiles() {
        listOf(path, "$path-wal", "$path-shm", "$path-journal").forEach {
            NSFileManager.defaultManager.removeItemAtPath(it, error = null)
        }
    }

    private fun open(): AppDatabase =
        Room.databaseBuilder<AppDatabase>(name = path)
            .setDriver(NativeSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    /**
     * Version 1 is version 2 without `ContactEntity.unreadProfileUpdates` and
     * `MemberProfileEntity.profileRevision`, the two tables that changed, nor what versions 3, 4, 5
     * and 6 add: so the file is made by this build, the columns taken off and the version put back.
     * The tables versions 3, 5 and 6 add are made only if they are not there, and can stay.
     */
    private suspend fun writeVersion1WithAliceAndCarol() {
        open().apply { contactDao.getUserUuids() }.close()

        val connection = NativeSQLiteDriver().open(path)

        connection.execSQL("ALTER TABLE ContactEntity DROP COLUMN unreadProfileUpdates")
        connection.execSQL("ALTER TABLE MemberProfileEntity DROP COLUMN profileRevision")
        dropVersion4Columns(connection)
        (VERSION_5_COLUMNS + VERSION_6_COLUMNS).forEach { connection.execSQL("ALTER TABLE $it") }
        connection.execSQL("UPDATE room_master_table SET identity_hash = '$VERSION_1_IDENTITY_HASH'")
        connection.execSQL("PRAGMA user_version = 1")
        connection.execSQL(
            """INSERT INTO ContactEntity
            (userUuid, profileEncryptionKey, handedProfileKeyHash, verifiedSafetyNumber, isBackedUp, isRemoved, rotatesProfileKey)
            VALUES ('$ALICE', x'0101', 'handed', NULL, 1, 0, 0)""",
        )
        connection.execSQL(
            """INSERT INTO MemberProfileEntity
            (userUuid, profileEncryptionKey, isFromOwner, ownerKeySentAt, fullName, nameKeyHash, isBackedUp)
            VALUES ('$CAROL', x'0202', 1, 1000, 'Carol', 'carol', 1)""",
        )
        connection.close()
    }

    /** Takes off what version 4 adds, see [AppDatabase]. */
    private fun dropVersion4Columns(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE GroupEntity DROP COLUMN leafRenewalDueAt")
        connection.execSQL("ALTER TABLE GroupEntity DROP COLUMN isLeafFromLastResort")
        connection.execSQL("ALTER TABLE PendingMembershipChangeEntity DROP COLUMN sentAt")
    }

    /**
     * Version 3 is version 4 without `GroupEntity.leafRenewalDueAt` and `isLeafFromLastResort`, and
     * `PendingMembershipChangeEntity.sentAt`, nor what versions 5 and 6 add: so the file is made by
     * this build, with a group the user is in and a change of theirs pending there, the columns taken
     * off and the version put back.
     */
    private suspend fun writeVersion3WithAGroup() {
        open().apply {
            groupDao.insert(
                GroupEntity(
                    uuid = GROUP,
                    title = "Ski trip",
                    description = "",
                    currency = CurrencyCatalog.defaultCurrency,
                    infoRevision = 1,
                    ownerUuid = ALICE,
                    mlsGroupId = byteArrayOf(3, 3),
                    groupKey = byteArrayOf(4, 4),
                    keyGeneration = 2,
                    isBackedUp = true,
                    isLeft = false,
                    handedProfileKeyHash = null,
                ),
            )
            groupDao.upsertMembershipChange(
                PendingMembershipChangeEntity(
                    groupUuid = GROUP,
                    kind = MembershipChangeKind.DEPARTED_REMOVAL,
                    body = "{}",
                    commitEpoch = 2,
                ),
            )
        }.close()

        val connection = NativeSQLiteDriver().open(path)

        dropVersion4Columns(connection)
        (VERSION_5_COLUMNS + VERSION_6_COLUMNS).forEach { connection.execSQL("ALTER TABLE $it") }
        connection.execSQL("UPDATE room_master_table SET identity_hash = '$VERSION_3_IDENTITY_HASH'")
        connection.execSQL("PRAGMA user_version = 3")
        connection.close()
    }

    /**
     * Version 4 is version 5 without `PendingChannelUpdateEntity`,
     * `DirectChannelEntity.leafRenewalDueAt` and `peerEpoch`, and `ContactRequestEntity.isFromLastResort`,
     * nor what version 6 adds: so the file is made by this build, with a channel and an opened request,
     * the table dropped, the columns taken off and the version put back.
     */
    private suspend fun writeVersion4WithAChannelAndARequest() {
        open().apply {
            directChannelDao.upsert(
                DirectChannelEntity(
                    peerUuid = BOB,
                    mlsGroupId = byteArrayOf(5, 5),
                    previousMlsGroupId = null,
                    olderMlsGroupId = null,
                    pendingWelcome = null,
                    pendingWelcomeSince = null,
                    replyBudgetFullAt = 1000,
                ),
            )
            contactRequestDao.insertNew(
                listOf(
                    ContactRequestEntity(
                        uuid = REQUEST,
                        senderUserUuid = CAROL,
                        ciphertext = "request",
                        createdAt = "2027-01-15T08:00:00.000Z",
                        mlsGroupId = byteArrayOf(6, 6),
                        profileEncryptionKey = byteArrayOf(7, 7),
                    ),
                ),
            )
        }.close()

        val connection = NativeSQLiteDriver().open(path)

        connection.execSQL("DROP TABLE PendingChannelUpdateEntity")
        (VERSION_5_COLUMNS + VERSION_6_COLUMNS).forEach { connection.execSQL("ALTER TABLE $it") }
        connection.execSQL("UPDATE room_master_table SET identity_hash = '$VERSION_4_IDENTITY_HASH'")
        connection.execSQL("PRAGMA user_version = 4")
        connection.close()
    }

    /**
     * Version 5 is version 6 without `GroupKeyAlertEntity`, `ChannelKeyAlertEntity`, and
     * `GroupKeyEntity.commitMessageUuid` and `isOwnCommit`: so the file is made by this build, with a
     * key of a group, the tables dropped, the columns taken off and the version put back.
     */
    private suspend fun writeVersion5WithAGroupKey() {
        open().apply {
            groupDao.upsertKeys(listOf(GroupKeyEntity(groupUuid = GROUP, generation = 2, groupKey = byteArrayOf(4, 4))))
        }.close()

        val connection = NativeSQLiteDriver().open(path)

        connection.execSQL("DROP TABLE GroupKeyAlertEntity")
        connection.execSQL("DROP TABLE ChannelKeyAlertEntity")
        VERSION_6_COLUMNS.forEach { connection.execSQL("ALTER TABLE $it") }
        connection.execSQL("UPDATE room_master_table SET identity_hash = '$VERSION_5_IDENTITY_HASH'")
        connection.execSQL("PRAGMA user_version = 5")
        connection.close()
    }

    /**
     * A key derived before version 6 reads as taken neither from a Commit read nor from one of the
     * user's, a Commit handed back then held to the links the server lists to be told from a
     * replacement, see `group.GroupSync`; and the alerts start out empty.
     */
    @Test
    fun `a group key written by version 5 comes through to version 6 taken from no known Commit`() = runBlocking<Unit> {
        writeVersion5WithAGroupKey()

        val database = open()

        try {
            val key = assertNotNull(database.groupDao.getKey(groupUuid = GROUP, generation = 2))

            assertContentEquals(byteArrayOf(4, 4), key.groupKey)
            assertNull(key.commitMessageUuid)
            assertFalse(key.isOwnCommit)
            assertTrue(database.keyAlertDao.getGroupAlerts().map { it.groupUuid }.isEmpty())

            assertTrue(
                database.keyAlertDao.recordGroupAlert(
                    GroupKeyAlertEntity(groupUuid = GROUP, memberUuid = BOB, epoch = 2, messageUuid = "m1", pinnedAtAlert = null),
                ),
            )
            assertFalse(
                database.keyAlertDao.recordGroupAlert(
                    GroupKeyAlertEntity(groupUuid = GROUP, memberUuid = CAROL, epoch = 3, messageUuid = "m2", pinnedAtAlert = null),
                ),
            )
            assertEquals(BOB, database.keyAlertDao.getGroupAlert(groupUuid = GROUP)?.memberUuid)
        } finally {
            database.close()
        }
    }

    /**
     * The channel's first renewal is drawn by the next sync, see `channel.ChannelLeafRenewal`, and
     * its peer taken to be in step until read; the request reads as opened from a one-time key
     * package, which renews nothing at once.
     */
    @Test
    fun `a channel and a request written by version 4 come through to version 5`() = runBlocking<Unit> {
        writeVersion4WithAChannelAndARequest()

        val database = open()

        try {
            val channel = assertNotNull(database.directChannelDao.get(peerUuid = BOB))

            assertContentEquals(byteArrayOf(5, 5), channel.mlsGroupId)
            assertEquals(1000L, channel.replyBudgetFullAt)
            assertNull(channel.leafRenewalDueAt)
            assertNull(channel.peerEpoch)
            assertTrue(database.directChannelDao.getPendingUpdates().isEmpty())

            val request = assertNotNull(database.contactRequestDao.getOpened(uuid = REQUEST))

            assertContentEquals(byteArrayOf(6, 6), request.mlsGroupId)
            assertFalse(request.isFromLastResort)

            database.directChannelDao.insertPendingUpdate(
                PendingChannelUpdateEntity(
                    peerUuid = BOB,
                    mlsGroupId = byteArrayOf(5, 5),
                    commitMessage = byteArrayOf(8),
                    commitEpoch = 3,
                ),
            )
            database.directChannelDao.takeAppliedUpdate(
                update = assertNotNull(database.directChannelDao.getPendingUpdate(peerUuid = BOB)),
                dueAt = 42,
            )

            val renewed = assertNotNull(database.directChannelDao.get(peerUuid = BOB))

            assertEquals(42L, renewed.leafRenewalDueAt)
            assertEquals(3L, renewed.peerEpoch)
            assertNull(database.directChannelDao.getPendingUpdate(peerUuid = BOB))
        } finally {
            database.close()
        }
    }

    /** Its first renewal is drawn by the next sync, see `group.GroupSync.renewLeaves`. */
    @Test
    fun `a group written by version 3 comes through to version 4 with no renewal due yet`() = runBlocking<Unit> {
        writeVersion3WithAGroup()

        val database = open()

        try {
            val group = assertNotNull(database.groupDao.get(uuid = GROUP))

            assertEquals("Ski trip", group.title)
            assertEquals(2L, group.keyGeneration)
            assertContentEquals(byteArrayOf(3, 3), group.mlsGroupId)
            assertNull(group.leafRenewalDueAt)
            assertFalse(group.isLeafFromLastResort)

            val change = database.groupDao.getMembershipChanges().single()

            assertEquals(MembershipChangeKind.DEPARTED_REMOVAL, change.kind)
            assertNull(change.sentAt)

            database.groupDao.setLeafRenewalDueAt(uuid = GROUP, leafRenewalDueAt = 42)
            database.groupDao.setMembershipChangeSentAt(groupUuid = GROUP, sentAt = 7)

            assertEquals(42L, database.groupDao.get(uuid = GROUP)?.leafRenewalDueAt)
            assertEquals(7L, database.groupDao.getMembershipChanges().single().sentAt)
        } finally {
            database.close()
        }
    }

    @Test
    fun `a contact written by version 1 comes through to version 2 read as never updated`() = runBlocking<Unit> {
        writeVersion1WithAliceAndCarol()

        val database = open()

        try {
            val alice = assertNotNull(database.contactDao.get(userUuid = ALICE))

            assertContentEquals(byteArrayOf(1, 1), alice.profileEncryptionKey)
            assertEquals("handed", alice.handedProfileKeyHash)
            assertTrue(alice.isBackedUp)
            assertEquals(0, alice.unreadProfileUpdates)
            assertTrue(database.contactDao.getUpdatedSinceRead().isEmpty())

            database.contactDao.countProfileUpdate(userUuid = ALICE)

            assertEquals(listOf(ALICE), database.contactDao.getUpdatedSinceRead().map { it.userUuid })
        } finally {
            database.close()
        }
    }

    /** Her name is read again at the first post of hers telling of an edit, whichever it is. */
    @Test
    fun `a member written by version 1 comes through to version 2 told of no edit`() = runBlocking<Unit> {
        writeVersion1WithAliceAndCarol()

        val database = open()

        try {
            val carol = assertNotNull(database.memberProfileDao.get(userUuid = CAROL))

            assertEquals("Carol", carol.fullName)
            assertEquals("carol", carol.nameKeyHash)
            assertEquals(1000L, carol.ownerKeySentAt)
            assertNull(carol.profileRevision)
        } finally {
            database.close()
        }
    }
}
