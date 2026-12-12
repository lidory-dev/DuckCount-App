package database.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A group this device rejoined after a log-out that no member it trusts has been heard in since,
 * see `group.GroupRejoiner`: a group the server, helped by somebody this device trusts, could have
 * made up under its UUID, which whoever made it reads. Until one of [confirmerUuids] is heard in it,
 * a Commit changing its members or an application message read in it, nothing new is written in it,
 * none of its older keys is linked to the newer, and neither the key to the user's profile nor a
 * GroupInfo goes into it, see `group.GroupRejoinConfirmation`.
 *
 * Its members' devices answer a rejoin as they read it, see `group.GroupSync`, so it lasts a minute
 * or two when they are about. A log-out takes it, the next log-in rejoining the group again.
 */
@Entity
class RejoinConfirmationEntity(
    @PrimaryKey(autoGenerate = false) val groupUuid: String,

    /**
     * The members whose word confirms the group, comma-separated: none of them can be whoever made a
     * copy of it up alone, see `group.GroupRejoinConfirmation`.
     */
    val confirmerUuids: String,
)
