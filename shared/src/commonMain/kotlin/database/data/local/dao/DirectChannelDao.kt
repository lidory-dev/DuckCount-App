package database.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.PendingChannelUpdateEntity

@Dao
interface DirectChannelDao {
    /** The channel to [peerUuid], or null when this device has never had one. */
    @Query("SELECT * FROM DirectChannelEntity WHERE peerUuid = :peerUuid")
    suspend fun get(peerUuid: String): DirectChannelEntity?

    /**
     * Records a channel whole, which is the only way it is ever written.
     *
     * The group and the Welcome that lets the peer into it are one fact: a Welcome left
     * attached to a group it does not open would be sent with every message and never
     * work, and a group with its Welcome dropped could never be joined at all.
     */
    @Upsert
    suspend fun upsert(channel: DirectChannelEntity)

    /** Records that the peer is in the group, so nothing more has to carry the Welcome. */
    @Query(
        """UPDATE DirectChannelEntity
        SET pendingWelcome = NULL, pendingWelcomeSince = NULL, welcomeAttachCount = 0
        WHERE peerUuid = :peerUuid""",
    )
    suspend fun markJoined(peerUuid: String)

    /** Records that the peer's budget of replies is whole again at [fullAt]. */
    @Query("UPDATE DirectChannelEntity SET replyBudgetFullAt = :fullAt WHERE peerUuid = :peerUuid")
    suspend fun setReplyBudgetFullAt(peerUuid: String, fullAt: Long)

    /** Records that one more message carried the pending Welcome. */
    @Query("UPDATE DirectChannelEntity SET welcomeAttachCount = welcomeAttachCount + 1 WHERE peerUuid = :peerUuid")
    suspend fun countWelcomeAttachment(peerUuid: String)

    /**
     * Drops the groups of the channel to [peerUuid], keeping the row.
     *
     * The row stays because the peer may still need reaching: a removed contact can still
     * hold the key to an expense the two of them share, and the next send simply builds a
     * new group. Deleting the MLS state the ids name is the caller's business.
     *
     * The budget of replies stays too: a peer removed and added back is the same peer.
     */
    @Query(
        """UPDATE DirectChannelEntity
        SET mlsGroupId = NULL, previousMlsGroupId = NULL, olderMlsGroupId = NULL,
            pendingWelcome = NULL, pendingWelcomeSince = NULL, welcomeAttachCount = 0,
            leafRenewalDueAt = NULL, peerEpoch = NULL
        WHERE peerUuid = :peerUuid""",
    )
    suspend fun clear(peerUuid: String)

    /** Every channel holding a group, whose leaf in it may be due, see `channel.ChannelLeafRenewal`. */
    @Query("SELECT * FROM DirectChannelEntity WHERE mlsGroupId IS NOT NULL")
    suspend fun getHeld(): List<DirectChannelEntity>

    /**
     * Records that the user's leaf in [mlsGroupId] is next due at [dueAt], see
     * [DirectChannelEntity.leafRenewalDueAt], unless the channel to [peerUuid] moved on from it.
     */
    @Query(
        """UPDATE DirectChannelEntity SET leafRenewalDueAt = :dueAt
        WHERE peerUuid = :peerUuid AND mlsGroupId = :mlsGroupId""",
    )
    suspend fun setLeafRenewalDueAt(peerUuid: String, mlsGroupId: ByteArray, dueAt: Long)

    /**
     * Records that [peerUuid] was read at [epoch] of [mlsGroupId], see
     * [DirectChannelEntity.peerEpoch], unless the channel to them moved on from it, or they were read
     * at a later one already.
     */
    @Query(
        """UPDATE DirectChannelEntity SET peerEpoch = :epoch
        WHERE peerUuid = :peerUuid AND mlsGroupId = :mlsGroupId AND (peerEpoch IS NULL OR peerEpoch < :epoch)""",
    )
    suspend fun notePeerEpoch(peerUuid: String, mlsGroupId: ByteArray, epoch: Long)

    /** Every update of the user's waiting on the server, see [PendingChannelUpdateEntity]. */
    @Query("SELECT * FROM PendingChannelUpdateEntity")
    suspend fun getPendingUpdates(): List<PendingChannelUpdateEntity>

    /** The update of the user's waiting on the server in a channel to [peerUuid], if any. */
    @Query("SELECT * FROM PendingChannelUpdateEntity WHERE peerUuid = :peerUuid")
    suspend fun getPendingUpdate(peerUuid: String): PendingChannelUpdateEntity?

    /** Records an update before it first goes out, see [PendingChannelUpdateEntity]. */
    @Insert
    suspend fun insertPendingUpdate(update: PendingChannelUpdateEntity)

    @Query("DELETE FROM PendingChannelUpdateEntity WHERE peerUuid = :peerUuid")
    suspend fun deletePendingUpdate(peerUuid: String)

    /**
     * Holds the update waiting on the server in a channel to [peerUuid] back until [resendAt], its
     * resends answered a plain `404` [notFoundResends] times, see [PendingChannelUpdateEntity.resendAt].
     */
    @Query(
        """UPDATE PendingChannelUpdateEntity SET resendAt = :resendAt, notFoundResends = :notFoundResends
        WHERE peerUuid = :peerUuid""",
    )
    suspend fun holdPendingUpdate(peerUuid: String, resendAt: Long, notFoundResends: Int)

    /**
     * Records that the user's update built in [commitEpoch] of [mlsGroupId] was applied, unless the
     * channel to [peerUuid] moved on from it: their leaf is next due at [dueAt], and the peer, if not
     * read since the group was recorded, is taken to be at [commitEpoch], see
     * [DirectChannelEntity.peerEpoch].
     */
    @Query(
        """UPDATE DirectChannelEntity SET leafRenewalDueAt = :dueAt, peerEpoch = COALESCE(peerEpoch, :commitEpoch)
        WHERE peerUuid = :peerUuid AND mlsGroupId = :mlsGroupId""",
    )
    suspend fun markRenewed(peerUuid: String, mlsGroupId: ByteArray, commitEpoch: Long, dueAt: Long)

    /** Drops [update], which the server stored and this device applied, see [markRenewed]. */
    @Transaction
    suspend fun takeAppliedUpdate(update: PendingChannelUpdateEntity, dueAt: Long) {
        deletePendingUpdate(peerUuid = update.peerUuid)
        markRenewed(
            peerUuid = update.peerUuid,
            mlsGroupId = update.mlsGroupId,
            commitEpoch = update.commitEpoch,
            dueAt = dueAt,
        )
    }

    /**
     * Drops [update], which the server did not store, and has the user's leaf due again at [dueAt],
     * or when it was due, when null, see [setLeafRenewalDueAt].
     */
    @Transaction
    suspend fun dropUpdate(update: PendingChannelUpdateEntity, dueAt: Long?) {
        deletePendingUpdate(peerUuid = update.peerUuid)

        if (dueAt != null) setLeafRenewalDueAt(peerUuid = update.peerUuid, mlsGroupId = update.mlsGroupId, dueAt = dueAt)
    }

    /**
     * Drops the groups of the channel to [peerUuid], see [clear], with the update of the user's
     * waiting on the server there, which nothing could settle any more, and its key-change alert,
     * settled by the user, see `channel.ChannelKeyAlerts`, in one transaction.
     */
    @Transaction
    suspend fun forgetSettled(peerUuid: String) {
        clear(peerUuid = peerUuid)
        deletePendingUpdate(peerUuid = peerUuid)
        deleteKeyAlert(peerUuid = peerUuid)
    }

    /**
     * Drops the groups of the channel to [peerUuid], see [clear], with its key-change alert, in one
     * transaction: the peer is no contact any more, and the alert names a group gone, which nothing
     * could settle. Left there, it would count for nothing, see [KeyAlertDao.hasChannelAlert], until
     * an alert raised in a later channel to them took its place, see
     * [KeyAlertDao.recordChannelAlert], its update was read again in a group a deletion that failed
     * left, see [deleteKeyAlertIn], or a log-out.
     */
    @Transaction
    suspend fun forgetRemoved(peerUuid: String) {
        clear(peerUuid = peerUuid)
        deleteKeyAlert(peerUuid = peerUuid)
    }

    @Query("DELETE FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid")
    suspend fun deleteKeyAlert(peerUuid: String)

    /** Deletes the key-change alert of the channel to [peerUuid] when it names [mlsGroupId]. */
    @Query("DELETE FROM ChannelKeyAlertEntity WHERE peerUuid = :peerUuid AND mlsGroupId = :mlsGroupId")
    suspend fun deleteKeyAlertIn(peerUuid: String, mlsGroupId: ByteArray)

    /**
     * Whether the channel to [peerUuid] holds [mlsGroupId], its own group or one of the two it keeps
     * before it, or may come to: the group of a request of theirs the user opened, which accepting it
     * makes the channel, or of the user's to them, which their answer does, see
     * `ContactRequestRepository`.
     */
    @Query(
        """SELECT EXISTS (SELECT 1 FROM DirectChannelEntity
            WHERE peerUuid = :peerUuid AND :mlsGroupId IN (mlsGroupId, previousMlsGroupId, olderMlsGroupId))
        OR EXISTS (SELECT 1 FROM ContactRequestEntity WHERE senderUserUuid = :peerUuid AND mlsGroupId = :mlsGroupId)
        OR EXISTS (
            SELECT 1 FROM OutgoingContactRequestEntity WHERE recipientUserUuid = :peerUuid AND mlsGroupId = :mlsGroupId
        )""",
    )
    suspend fun mayHold(peerUuid: String, mlsGroupId: ByteArray): Boolean
}
