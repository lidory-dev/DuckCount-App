package database.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A contact, [peerUuid], whose key changed outside any channel this device holds with them: a key
 * package of theirs, as the user added them to a group or created one with them, held another
 * signature key than the one this device pinned for them, [signatureKey], or their invitation to a
 * new channel did, the key then read from a key package of theirs once the user verifies it, see
 * `channel.ChannelKeyAlerts`. Their key changes when their vault loses the one it backed up, or
 * somebody passes a key of their own off as theirs, which only the user, comparing safety numbers
 * with them out of band, can tell.
 *
 * Nothing they send is read while it lasts, their messages left on the server unacknowledged, the
 * invitation among them, see `message.DirectMessageSync`, and nothing of the user's reaches them
 * either, the library refusing their key packages. It goes once the user settles it: the key found
 * genuine and pinned, what they sent is read, the invitation joined; found not, they are blocked, see
 * [IdentityConflictEntity]. It goes too once the user confirms their key through another alert naming
 * them. A log-out takes it.
 *
 * A plain class rather than a data class: its byte array would compare by identity.
 */
@Entity
class ContactKeyChangeEntity(
    @PrimaryKey(autoGenerate = false) val peerUuid: String,

    /** The signature key a key package of theirs held, or null until one is read. */
    val signatureKey: ByteArray?,

    /** Whether the user was told of it in a notification, see `group.KeyChangeAnnouncements`. */
    val isAnnounced: Boolean = false,
)
