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
 * found genuine, the group is rejoined under the new pin, or, no key read any more once the user
 * verified another for the member since, read again from the Commit, see `group.KeyToVerify.Trusted`;
 * found not, the user leaves the group, or, its creator, removes the member. It goes too once the
 * user confirms the member's key through another alert naming them, the group read again then, the
 * Commit taken under the new pin or raising an alert anew; and once the server no longer lists
 * [messageUuid], having reverted the Commit for its creator's replacement, which the group reads
 * then. A log-out takes it, the group with it.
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

    /**
     * The message holding the refused Commit, left unacknowledged on the server: once the server no
     * longer lists it, it reverted the Commit for its owner's replacement, see `group.GroupSync`.
     */
    val messageUuid: String,

    /**
     * The key this device pinned for [memberUuid] when the Commit was refused, null had it none: a
     * key found equal to it is nothing to verify, and one equal to the pin since, but not to it, is
     * one the user verified already, see `group.GroupKeyAlerts.keyToVerify`. The tree holding them
     * under it, their key is read from a GroupInfo instead.
     */
    val pinnedAtAlert: ByteArray?,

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
 * the channel is deleted and the peer blocked, see [IdentityConflictEntity]. It goes too once the
 * user confirms the peer's key through another alert naming them, and once the peer is no contact
 * any more, the channel's groups with it. A log-out takes it. One naming a group the channel no
 * longer holds, recorded as the peer was removed, say, holds nothing back, the update it names
 * settled unread once read again, see `message.DirectMessageSync`, is neither shown nor announced,
 * and gives way to the next alert raised in a group the channel holds, see
 * `database.data.local.dao.KeyAlertDao`. One raised in the group of a contact request, which the
 * channel may come to hold, holds back what the peer sends from that update on, and is shown once
 * the channel holds that group.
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

    /** The message holding the refused update, left unacknowledged on the server with what came after it. */
    val messageUuid: String,

    /**
     * The key this device pinned for [peerUuid] when the update was refused, null had it none, see
     * [GroupKeyAlertEntity.pinnedAtAlert] and `channel.ChannelKeyAlerts.keyToVerify`.
     */
    val pinnedAtAlert: ByteArray?,

    /** Whether the user was told of it in a notification, see `group.KeyChangeAnnouncements`. */
    val isAnnounced: Boolean = false,
)
