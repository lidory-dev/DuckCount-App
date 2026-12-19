package database.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import database.data.local.entity.ChannelKeyAlertEntity
import database.data.local.entity.ContactKeyChangeEntity
import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.GroupKeyAlertEntity
import kotlinx.coroutines.flow.Flow

/** The key-change alerts of groups and channels, see [GroupKeyAlertEntity] and [ChannelKeyAlertEntity]. */
@Dao
interface KeyAlertDao {
    /**
     * Records [alert], unless the group has one already, which stays as it was: the group is read
     * no further than its Commit. Returns whether it was recorded.
     */
    suspend fun recordGroupAlert(alert: GroupKeyAlertEntity): Boolean = insertGroupAlert(alert) != -1L

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertGroupAlert(alert: GroupKeyAlertEntity): Long

    @Query("SELECT * FROM GroupKeyAlertEntity WHERE groupUuid = :groupUuid")
    suspend fun getGroupAlert(groupUuid: String): GroupKeyAlertEntity?

    @Query("SELECT * FROM GroupKeyAlertEntity WHERE groupUuid = :groupUuid")
    fun getGroupAlertAsFlow(groupUuid: String): Flow<GroupKeyAlertEntity?>

    /** Whether the group [groupUuid] waits on a key-change alert, see [GroupKeyAlertEntity]. */
    @Query("SELECT EXISTS (SELECT 1 FROM GroupKeyAlertEntity WHERE groupUuid = :groupUuid)")
    suspend fun hasGroupAlert(groupUuid: String): Boolean

    /** The alert of every group waiting on one. */
    @Query("SELECT * FROM GroupKeyAlertEntity")
    suspend fun getGroupAlerts(): List<GroupKeyAlertEntity>

    @Query("DELETE FROM GroupKeyAlertEntity WHERE groupUuid = :groupUuid")
    suspend fun deleteGroupAlert(groupUuid: String)

    /**
     * Records [alert], unless the channel to its peer has one already, which stays as it was, but for
     * one naming no group the channel holds any more, see [hasChannelAlert], which gives way to
     * [alert] when the channel holds [alert]'s group. Returns whether it was recorded.
     */
    @Transaction
    suspend fun recordChannelAlert(alert: ChannelKeyAlertEntity): Boolean {
        if (isChannelGroup(peerUuid = alert.peerUuid, mlsGroupId = alert.mlsGroupId)) {
            deleteOrphanedChannelAlert(peerUuid = alert.peerUuid)
        }

        return insertChannelAlert(alert) != -1L
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertChannelAlert(alert: ChannelKeyAlertEntity): Long

    /** Whether [mlsGroupId] is one of the groups the channel to [peerUuid] holds, see [DirectChannelEntity]. */
    @Query(
        """SELECT EXISTS (SELECT 1 FROM DirectChannelEntity
        WHERE peerUuid = :peerUuid AND :mlsGroupId IN (mlsGroupId, previousMlsGroupId, olderMlsGroupId))""",
    )
    suspend fun isChannelGroup(peerUuid: String, mlsGroupId: ByteArray): Boolean

    /** Deletes the alert of the channel to [peerUuid] when it names no group the channel holds, see [hasChannelAlert]. */
    @Query(
        """DELETE FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid AND NOT EXISTS (
            SELECT 1 FROM DirectChannelEntity AS c WHERE c.peerUuid = ChannelKeyAlertEntity.peerUuid
            AND ChannelKeyAlertEntity.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId)
        )""",
    )
    suspend fun deleteOrphanedChannelAlert(peerUuid: String)

    /** The alert the channel to [peerUuid] waits on, see [hasChannelAlert], or null. */
    @Query(
        """SELECT a.* FROM ChannelKeyAlertEntity AS a JOIN DirectChannelEntity AS c ON c.peerUuid = a.peerUuid
        WHERE a.peerUuid = :peerUuid AND a.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId)""",
    )
    suspend fun getChannelAlert(peerUuid: String): ChannelKeyAlertEntity?

    /** See [getChannelAlert], again whenever it changes. */
    @Query(
        """SELECT a.* FROM ChannelKeyAlertEntity AS a JOIN DirectChannelEntity AS c ON c.peerUuid = a.peerUuid
        WHERE a.peerUuid = :peerUuid AND a.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId)""",
    )
    fun getChannelAlertAsFlow(peerUuid: String): Flow<ChannelKeyAlertEntity?>

    /**
     * Whether the channel to [peerUuid] waits on a key-change alert, see [ChannelKeyAlertEntity]: one
     * naming a group the channel holds, its own or one of the two it keeps before it. One naming
     * none of them is neither shown, settled nor announced, see [getChannelAlert] and
     * [getUnannouncedChannelAlerts]. Recorded as the peer was removed as a contact, say, it holds
     * nothing back: the channel sends nothing in that group any more, and the update it names is
     * settled unread once read again, see `message.DirectMessageSync`. Raised in the group of a
     * contact request, which the channel may come to hold, it holds back only what the peer sends
     * from that update on, until the channel holds that group and it counts.
     */
    @Query(
        """SELECT EXISTS (SELECT 1 FROM ChannelKeyAlertEntity AS a JOIN DirectChannelEntity AS c ON c.peerUuid = a.peerUuid
        WHERE a.peerUuid = :peerUuid AND a.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId))""",
    )
    suspend fun hasChannelAlert(peerUuid: String): Boolean

    /**
     * Every peer whose channel waits on a key-change alert, see [hasChannelAlert], or whose key
     * changed outside any channel, see [ContactKeyChangeEntity]: nothing from them is read.
     */
    @Query(
        """SELECT a.peerUuid FROM ChannelKeyAlertEntity AS a JOIN DirectChannelEntity AS c ON c.peerUuid = a.peerUuid
        WHERE a.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId)
        UNION SELECT peerUuid FROM ContactKeyChangeEntity""",
    )
    suspend fun getAlertedPeerUuids(): List<String>

    /**
     * Records that the key of [peerUuid] changed outside any channel, see [ContactKeyChangeEntity],
     * with the key a key package of theirs held, [signatureKey], when one was read, the newest read
     * replacing any kept: one told of already when [isAnnounced]. Says whether none was recorded
     * before.
     */
    @Transaction
    suspend fun recordContactKeyChange(peerUuid: String, signatureKey: ByteArray?, isAnnounced: Boolean): Boolean {
        val isNew = insertContactKeyChange(
            change = ContactKeyChangeEntity(peerUuid = peerUuid, signatureKey = signatureKey, isAnnounced = isAnnounced),
        ) != -1L

        if (!isNew && signatureKey != null) setContactKeyChangeKey(peerUuid = peerUuid, signatureKey = signatureKey)

        return isNew
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertContactKeyChange(change: ContactKeyChangeEntity): Long

    /** Records [signatureKey] as the key a key package of [peerUuid]'s held, see [ContactKeyChangeEntity.signatureKey]. */
    @Query("UPDATE ContactKeyChangeEntity SET signatureKey = :signatureKey WHERE peerUuid = :peerUuid")
    suspend fun setContactKeyChangeKey(peerUuid: String, signatureKey: ByteArray)

    @Query("SELECT * FROM ContactKeyChangeEntity WHERE peerUuid = :peerUuid")
    suspend fun getContactKeyChange(peerUuid: String): ContactKeyChangeEntity?

    @Query("SELECT * FROM ContactKeyChangeEntity WHERE peerUuid = :peerUuid")
    fun getContactKeyChangeAsFlow(peerUuid: String): Flow<ContactKeyChangeEntity?>

    @Query("DELETE FROM ContactKeyChangeEntity WHERE peerUuid = :peerUuid")
    suspend fun deleteContactKeyChange(peerUuid: String)

    @Query("DELETE FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid")
    suspend fun deleteChannelAlert(peerUuid: String)

    /**
     * Deletes every alert naming [memberUuid], of a group other than [groupUuid], or of the channel
     * to them, and the change of their key recorded outside any channel, see
     * [ContactKeyChangeEntity], in one transaction: the user pinned their key settling the alert of the group
     * [groupUuid], see `group.GroupKeyAlerts.confirm`, and every Commit or update those alerts held
     * is read again under that pin, taken, or raising an alert anew.
     */
    @Transaction
    suspend fun deleteOtherAlertsNaming(memberUuid: String, groupUuid: String) {
        deleteGroupAlertsNaming(memberUuid = memberUuid, exceptGroupUuid = groupUuid)
        deleteChannelAlert(peerUuid = memberUuid)
        deleteContactKeyChange(peerUuid = memberUuid)
    }

    /**
     * Deletes the alert of the channel to [peerUuid], the change of their key recorded outside any
     * channel, see [ContactKeyChangeEntity], and every group alert naming them, in one transaction:
     * the user pinned their key settling the channel's or the contact's, see
     * `channel.ChannelKeyAlerts.confirm`, and what each held is read again under that pin.
     */
    @Transaction
    suspend fun deleteAlertsNaming(peerUuid: String) {
        deleteChannelAlert(peerUuid = peerUuid)
        deleteContactKeyChange(peerUuid = peerUuid)
        deleteGroupAlertsNaming(memberUuid = peerUuid, exceptGroupUuid = null)
    }

    @Query("DELETE FROM GroupKeyAlertEntity WHERE memberUuid = :memberUuid AND (:exceptGroupUuid IS NULL OR groupUuid != :exceptGroupUuid)")
    suspend fun deleteGroupAlertsNaming(memberUuid: String, exceptGroupUuid: String?)

    @Query("SELECT * FROM GroupKeyAlertEntity WHERE isAnnounced = false")
    suspend fun getUnannouncedGroupAlerts(): List<GroupKeyAlertEntity>

    /** Every alert a channel waits on, see [hasChannelAlert], that the user was not told of yet. */
    @Query(
        """SELECT a.* FROM ChannelKeyAlertEntity AS a JOIN DirectChannelEntity AS c ON c.peerUuid = a.peerUuid
        WHERE a.isAnnounced = false AND a.mlsGroupId IN (c.mlsGroupId, c.previousMlsGroupId, c.olderMlsGroupId)""",
    )
    suspend fun getUnannouncedChannelAlerts(): List<ChannelKeyAlertEntity>

    @Query("UPDATE GroupKeyAlertEntity SET isAnnounced = true WHERE groupUuid = :groupUuid")
    suspend fun markGroupAlertAnnounced(groupUuid: String)

    @Query("UPDATE ChannelKeyAlertEntity SET isAnnounced = true WHERE peerUuid = :peerUuid")
    suspend fun markChannelAlertAnnounced(peerUuid: String)

    /** Every contact whose key changed outside any channel, see [ContactKeyChangeEntity], that the user was not told of yet. */
    @Query("SELECT * FROM ContactKeyChangeEntity WHERE isAnnounced = false")
    suspend fun getUnannouncedContactKeyChanges(): List<ContactKeyChangeEntity>

    @Query("UPDATE ContactKeyChangeEntity SET isAnnounced = true WHERE peerUuid = :peerUuid")
    suspend fun markContactKeyChangeAnnounced(peerUuid: String)
}
