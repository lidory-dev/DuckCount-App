package app.lidory.duckcount.groupList.model

/**
 * A key-change alert in a group: a change there holds a member, [memberName], or null while this
 * device has yet to read their name, under a key this device does not trust for them, and nothing
 * is written in the group until the user verified it, see
 * [app.lidory.duckcount.groupList.callBacks.GroupKeyAlertCallBacks]. [isCreator] when the user
 * created the group, who removes the member rather than leave it.
 */
data class KeyAlert(val memberName: String?, val isCreator: Boolean)
