package database.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * An update of the user's own leaf in a channel, see `channel.ChannelLeafRenewal`, that the server
 * has not been heard to store yet, or whose storing this device has yet to act on: the Commit as it
 * goes out, kept until then.
 *
 * Written before it first goes out, and sent again, byte for byte, by every later sync until the
 * server answers: an answer that never came back may well have been the server storing it, which
 * it answers a resend of the very same Commit as it answered the first, while another Commit would
 * be refused for the epoch this one took. A resend answered a plain `404`, which anything on the
 * way can answer, waits before it goes again, see [resendAt]. Meanwhile nothing the peer sent is
 * read, see `message.DirectMessageSync`: whatever they sent after taking it would be of an epoch
 * this device has not reached.
 *
 * One per peer at most, in the group it was built in, which the channel may have moved on from
 * since: the library keeps one Commit pending per group, and no update is built while one waits.
 *
 * A plain class rather than a data class: its byte arrays would compare by identity.
 */
@Entity
class PendingChannelUpdateEntity(
    @PrimaryKey(autoGenerate = false) val peerUuid: String,

    /** The group the update was built in, and pending in, see [DirectChannelEntity.mlsGroupId]. */
    val mlsGroupId: ByteArray,

    /** The Commit, as `MlsGroup.update` built it. */
    val commitMessage: ByteArray,

    /** The epoch the group was in when it was built, which it takes the group past once applied. */
    val commitEpoch: Long,

    /**
     * When it is next sent again, in milliseconds since the epoch, once a resend of it was answered a
     * plain `404`, which says nothing of an earlier send, see `channel.notFoundResendWait`; null to
     * send it again at the next sync, as when it lies further ahead than any wait, the clock set back.
     */
    val resendAt: Long? = null,

    /** How many of its resends were answered a plain `404`, which sets how long the next waits, see [resendAt]. */
    val notFoundResends: Int = 0,
)
