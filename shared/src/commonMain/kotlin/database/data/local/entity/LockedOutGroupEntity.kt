package database.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A group this device cannot rejoin, its tree holding the user under another signature key than
 * the one their identity has now: the user's key changed since a device of theirs was last in it,
 * their vault having lost the key it backed up, and the library takes no rejoin under a new key,
 * see `group.GroupRejoiner`. No rejoin is asked for it any more, and nothing is written in it, until
 * its creator removes the user and adds them back, which the user leaving the group lets them do
 * in one step. Gone once the group is joined again, left, or forgotten, and with a log-out.
 */
@Entity
class LockedOutGroupEntity(@PrimaryKey(autoGenerate = false) val groupUuid: String)
