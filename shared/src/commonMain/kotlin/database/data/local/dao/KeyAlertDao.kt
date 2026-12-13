package database.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import database.data.local.entity.ChannelKeyAlertEntity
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

    /** Every group waiting on a key-change alert. */
    @Query("SELECT groupUuid FROM GroupKeyAlertEntity")
    suspend fun getAlertedGroupUuids(): List<String>

    @Query("DELETE FROM GroupKeyAlertEntity WHERE groupUuid = :groupUuid")
    suspend fun deleteGroupAlert(groupUuid: String)

    /** Records [alert], unless the channel to its peer has one already. Returns whether it was recorded. */
    suspend fun recordChannelAlert(alert: ChannelKeyAlertEntity): Boolean = insertChannelAlert(alert) != -1L

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertChannelAlert(alert: ChannelKeyAlertEntity): Long

    @Query("SELECT * FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid")
    suspend fun getChannelAlert(peerUuid: String): ChannelKeyAlertEntity?

    @Query("SELECT * FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid")
    fun getChannelAlertAsFlow(peerUuid: String): Flow<ChannelKeyAlertEntity?>

    /** Every peer whose channel waits on a key-change alert, see [ChannelKeyAlertEntity]. */
    @Query("SELECT peerUuid FROM ChannelKeyAlertEntity")
    suspend fun getAlertedPeerUuids(): List<String>

    @Query("DELETE FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid")
    suspend fun deleteChannelAlert(peerUuid: String)

    /**
     * Deletes every alert naming [memberUuid], of a group other than [groupUuid], or of the channel
     * to them, in one transaction: the user pinned their key settling the alert of the group
     * [groupUuid], see `group.GroupKeyAlerts.confirm`, and every Commit or update those alerts held
     * is read again under that pin, taken, or raising an alert anew.
     */
    @Transaction
    suspend fun deleteOtherAlertsNaming(memberUuid: String, groupUuid: String) {
        deleteGroupAlertsNaming(memberUuid = memberUuid, exceptGroupUuid = groupUuid)
        deleteChannelAlert(peerUuid = memberUuid)
    }

    /**
     * Deletes the alert of the channel to [peerUuid] and every group alert naming them, in one
     * transaction: the user pinned their key settling the channel's, see
     * `channel.ChannelKeyAlerts.confirm`, and what each held is read again under that pin.
     */
    @Transaction
    suspend fun deleteAlertsNaming(peerUuid: String) {
        deleteChannelAlert(peerUuid = peerUuid)
        deleteGroupAlertsNaming(memberUuid = peerUuid, exceptGroupUuid = null)
    }

    @Query("DELETE FROM GroupKeyAlertEntity WHERE memberUuid = :memberUuid AND (:exceptGroupUuid IS NULL OR groupUuid != :exceptGroupUuid)")
    suspend fun deleteGroupAlertsNaming(memberUuid: String, exceptGroupUuid: String?)

    @Query("SELECT * FROM GroupKeyAlertEntity WHERE isAnnounced = false")
    suspend fun getUnannouncedGroupAlerts(): List<GroupKeyAlertEntity>

    @Query("SELECT * FROM ChannelKeyAlertEntity WHERE isAnnounced = false")
    suspend fun getUnannouncedChannelAlerts(): List<ChannelKeyAlertEntity>

    @Query("UPDATE GroupKeyAlertEntity SET isAnnounced = true WHERE groupUuid = :groupUuid")
    suspend fun markGroupAlertAnnounced(groupUuid: String)

    @Query("UPDATE ChannelKeyAlertEntity SET isAnnounced = true WHERE peerUuid = :peerUuid")
    suspend fun markChannelAlertAnnounced(peerUuid: String)
}
