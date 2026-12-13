package database.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A key-change alert in a group: a Commit there the library refused with
 * [uniffi.lidory_crypto_core.MlsException.IdentityKeyMismatch], naming [memberUuid], a member whose
 * key in the group is not the one this device pinned for them, see `group.GroupKeyAlerts`. Either
 * their key changed, or somebody passed a key of their own off as theirs, which only the user,
 * comparing safety numbers with that member out of band, can tell.
 *
 * The group is read no further while it lasts, the Commit left unacknowledged on the server, and
 * nothing is written in it, see `group.GroupSync`. It goes once the user settles it: the key
 * found genuine, the group is rejoined under the new pin; found not, the user leaves the group, or,
 * its creator, removes the member. A log-out takes it, the group with it.
 */
@Entity
class GroupKeyAlertEntity(
    @PrimaryKey(autoGenerate = false) val groupUuid: String,

    /** Who the refused Commit's key is for: its committer, or a member it seats. */
    val memberUuid: String,

    /**
     * The epoch the refused Commit was built in, the one this device stays in: its key is read from
     * a GroupInfo of the epoch after it alone, see `group.GroupKeyAlerts`.
     */
    val epoch: Long,

    /** Whether the user was told of it in a notification, see `group.KeyChangeAnnouncements`. */
    val isAnnounced: Boolean = false,
)

/**
 * A key-change alert in the channel to [peerUuid]: their update of their own leaf in the channel's
 * group [mlsGroupId] the library refused with
 * [uniffi.lidory_crypto_core.MlsException.IdentityKeyMismatch], their leaf holding another key than
 * the one this device pinned for them, see `channel.ChannelKeyAlerts`.
 *
 * Nothing from them is read while it lasts, their messages left on the server unacknowledged, see
 * `message.DirectMessageSync`. It goes once the user settles it: the key found genuine and pinned,
 * the channel is kept and what they sent is read, the update held passing the pin then; found not,
 * the channel is deleted and the peer blocked, see [IdentityConflictEntity]. A log-out takes it.
 *
 * A plain class rather than a data class: its byte array would compare by identity.
 */
@Entity
class ChannelKeyAlertEntity(
    @PrimaryKey(autoGenerate = false) val peerUuid: String,

    /** The group of the channel the update was refused in. */
    val mlsGroupId: ByteArray,

    /** The epoch the refused update was built in. */
    val epoch: Long,

    /** Whether the user was told of it in a notification, see `group.KeyChangeAnnouncements`. */
    val isAnnounced: Boolean = false,
)
