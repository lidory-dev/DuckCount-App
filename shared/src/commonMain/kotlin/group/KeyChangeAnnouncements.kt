package group

import database.data.local.dao.GroupDao
import database.data.local.dao.KeyAlertDao
import database.data.local.dao.UserDao

/**
 * A key-change alert the user is to be told of in a notification: in the group [groupUuid], titled
 * [groupTitle], see [GroupKeyAlerts], or, both null, in the channel to [memberUuid], or of their key
 * outside any channel, see `channel.ChannelKeyAlerts`. [memberName] is null while this device has yet
 * to read it.
 */
data class KeyChangeAnnouncement(
    val groupUuid: String?,
    val groupTitle: String?,
    val memberUuid: String,
    val memberName: String?,
)

/**
 * Hands each key-change alert recorded since to whoever tells the user of it, once, see
 * [database.data.local.entity.GroupKeyAlertEntity.isAnnounced]: the push sync on Android, the
 * foreground sync a push asked for on iOS. An alert recorded by a sync that tells nobody is told by
 * the next one that does, the group showing it meanwhile. A channel's is told only while it names a
 * group the channel holds, see [KeyAlertDao.getUnannouncedChannelAlerts].
 */
class KeyChangeAnnouncements(
    private val keyAlertDao: KeyAlertDao,
    private val groupDao: GroupDao,
    private val userDao: UserDao,
) {
    /** Every alert not told of yet, each recorded as told as it is handed over. */
    suspend fun takeUnannounced(): List<KeyChangeAnnouncement> {
        val inGroups = keyAlertDao.getUnannouncedGroupAlerts().mapNotNull { alert ->
            keyAlertDao.markGroupAlertAnnounced(groupUuid = alert.groupUuid)

            val group = groupDao.get(uuid = alert.groupUuid) ?: return@mapNotNull null

            KeyChangeAnnouncement(
                groupUuid = alert.groupUuid,
                groupTitle = group.title,
                memberUuid = alert.memberUuid,
                memberName = userDao.getDisplayName(uuid = alert.memberUuid),
            )
        }

        val inChannels = keyAlertDao.getUnannouncedChannelAlerts().map { alert ->
            keyAlertDao.markChannelAlertAnnounced(peerUuid = alert.peerUuid)

            KeyChangeAnnouncement(
                groupUuid = null,
                groupTitle = null,
                memberUuid = alert.peerUuid,
                memberName = userDao.getDisplayName(uuid = alert.peerUuid),
            )
        }

        val ofContacts = keyAlertDao.getUnannouncedContactKeyChanges().map { change ->
            keyAlertDao.markContactKeyChangeAnnounced(peerUuid = change.peerUuid)

            KeyChangeAnnouncement(
                groupUuid = null,
                groupTitle = null,
                memberUuid = change.peerUuid,
                memberName = userDao.getDisplayName(uuid = change.peerUuid),
            )
        }

        return inGroups + inChannels + ofContacts
    }
}
